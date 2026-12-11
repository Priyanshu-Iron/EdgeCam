"""Evaluation metrics for the M2 pipeline (spec section 10): noise reduction, alignment, time and memory, report table."""
import json
import math
import re
import subprocess
from pathlib import Path

import numpy as np

from . import burst, cfa

MERGED_FULL_SCALE = 65535.0
# The files pipeline-cli writes into its --out folder; removed before each run so a stale one is never read.
CLI_OUTPUTS = ("report.json", "merged.dng", "merged.dng.tmp", "final.png", "final.jpg")
# Above this fraction of merged samples at black, the noise reduction is flagged as biased by clipping: the merged DNG
# clamps negative values at black (spec 6.7), which cuts the merged high-pass sigma, while the reference plane is not
# clamped.
CLIP_FLAG = 0.01


def _box_mean_valid(plane: np.ndarray, size: int) -> np.ndarray:
    """size x size box mean at every position where the whole box lies inside the plane (summed-area table, float64)."""
    c = np.zeros((plane.shape[0] + 1, plane.shape[1] + 1))
    c[1:, 1:] = plane.cumsum(0).cumsum(1)
    s = c[size:, size:] - c[:-size, size:] - c[size:, :-size] + c[:-size, :-size]
    return s / (size * size)


def _highpass(plane: np.ndarray, size: int) -> np.ndarray:
    plane = np.asarray(plane, dtype=np.float64)
    if min(plane.shape) < size:
        raise ValueError(f"plane {plane.shape} is smaller than the {size} x {size} box")
    lo = (size - 1) // 2
    mean = _box_mean_valid(plane, size)
    inner = plane[lo:lo + mean.shape[0], lo:lo + mean.shape[1]]
    return inner - mean


def highpass_sigma(plane: np.ndarray, size: int = 5) -> float:
    """Standard deviation of plane - box_mean(plane, size), corrected by sqrt(size^2 / (size^2 - 1)) so white noise gives its sigma."""
    n = size * size
    return float(_highpass(plane, size).std() * math.sqrt(n / (n - 1)))


def flattest_patches(plane: np.ndarray, variance_of_signal, count: int = 32, size: int = 64) -> list:
    """Non-overlapping size x size patches as (x, y) of their top-left corner, ranked by high-pass variance divided by the
    noise model's variance at the patch mean (lowest, so flattest, first)."""
    plane = np.asarray(plane, dtype=np.float64)
    scored = []
    for y in range(0, plane.shape[0] - size + 1, size):
        for x in range(0, plane.shape[1] - size + 1, size):
            patch = plane[y:y + size, x:x + size]
            expected = float(variance_of_signal(float(patch.mean())))
            if not math.isfinite(expected) or expected <= 0:
                continue
            scored.append((float(_highpass(patch, 5).var()) / expected, y, x))
    scored.sort()
    return [(x, y) for _, y, x in scored[:count]]


def noise_reduction(ref_plane: np.ndarray, merged_plane: np.ndarray, patches: list, size: int = 64):
    """Median over patches of highpass_sigma(reference) / highpass_sigma(merged); None without patches."""
    ratios = []
    for x, y in patches:
        merged = highpass_sigma(np.asarray(merged_plane)[y:y + size, x:x + size])
        if merged > 0:
            ratios.append(highpass_sigma(np.asarray(ref_plane)[y:y + size, x:x + size]) / merged)
    return float(np.median(ratios)) if ratios else None


def clipped_fraction(merged_plane: np.ndarray, patches: list, size: int = 64) -> float:
    """Fraction of the merged samples in the patches that sit at black (<= 0 DN above black); 0 without patches."""
    plane = np.asarray(merged_plane)
    values = [plane[y:y + size, x:x + size] for x, y in patches]
    if not values:
        return 0.0
    return float(np.mean(np.concatenate([v.ravel() for v in values]) <= 0))


def merged_plane_dn(dng_path: Path, white: float, black: float, position: int) -> np.ndarray:
    """The pipeline's merged DNG stores DN above black scaled to 16 bits (black 0, white 65535); returns one CFA plane in DN."""
    frame = burst.read_dng(Path(dng_path)).astype(np.float64)
    plane = cfa.split_planes(frame)[position]
    return plane / MERGED_FULL_SCALE * (float(white) - float(black))


def parse_time_l(stderr: str) -> dict:
    """Wall seconds and maximum resident set size (bytes) from macOS /usr/bin/time -l output; None when absent."""
    wall = re.search(r"^\s*([0-9.]+)\s+real\b", stderr, re.M)
    rss = re.search(r"^\s*(\d+)\s+maximum resident set size", stderr, re.M)
    return {"wall_s": float(wall.group(1)) if wall else None, "max_rss_bytes": int(rss.group(1)) if rss else None}


def cli_error_message(stderr: str, report_path: Path) -> str:
    """The CLI's error text: `error.message` from report.json when present, else the last stderr line starting
    `pipeline-cli:` (the usage text and /usr/bin/time -l counters that follow it are skipped), else "no message"."""
    try:
        err = json.loads(Path(report_path).read_text()).get("error")
        if isinstance(err, dict) and isinstance(err.get("message"), str) and err["message"].strip():
            return err["message"].strip()
    except (OSError, ValueError, AttributeError):
        pass
    tagged = [ln.strip() for ln in stderr.splitlines() if ln.strip().startswith("pipeline-cli:")]
    return tagged[-1] if tagged else "no message"


def alignment_summary(report: dict) -> dict:
    entries = [e for e in report.get("alignment") or [] if isinstance(e, dict)]
    med = [e["medianResidualRatio"] for e in entries if e.get("medianResidualRatio") is not None]
    p90 = [e["p90ResidualRatio"] for e in entries if e.get("p90ResidualRatio") is not None]
    return {"median_residual": float(np.median(med)) if med else None, "max_p90_residual": float(max(p90)) if p90 else None}


def _frames_used(report: dict):
    """N from the report's top-level `framesUsed` (a list of frame indices); None when absent or malformed."""
    used = report.get("framesUsed")
    if isinstance(used, list) and used and all(isinstance(i, int) and not isinstance(i, bool) for i in used):
        return len(used)
    return None


def _noise_variance_fn(entry: dict, position: int, white: float, black: float):
    """var(signal DN) from the HAL noise profile of the reference frame (the model the CLI falls back to uncalibrated)."""
    s, o = entry["noiseProfile"][2 * position], entry["noiseProfile"][2 * position + 1]
    rng = white - black
    return lambda dn: s * rng * dn + o * rng * rng


def evaluate_burst(cli: Path, burst_dir: Path, calibration, out_dir: Path, max_frames: int = 15, flat: bool = False,
                   params: Path = None) -> dict:
    """Run the CLI under /usr/bin/time -l and measure it. Every failure is reported in the row ("error"), never hidden."""
    burst_dir, out_dir = Path(burst_dir), Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    for name in CLI_OUTPUTS:   # clear the previous run's outputs: a failed run must not read them
        (out_dir / name).unlink(missing_ok=True)
    row = {"burst": burst_dir.name, "flat": flat, "noiseReduction": None, "idealSqrtN": None, "framesUsed": None,
           "framesNote": None, "medianResidual": None, "maxP90Residual": None, "wallS": None, "totalMs": None, "maxRssBytes": None,
           "trackedPeakBytes": None, "clippedFraction": None, "note": None, "error": None}
    cmd = ["/usr/bin/time", "-l", str(cli), str(burst_dir), "--out", str(out_dir), "--max-frames", str(max_frames)]
    cmd += ["--calibration", str(calibration)] if calibration else ["--no-calibration"]
    if params:
        cmd += ["--params", str(params)]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    timing = parse_time_l(proc.stderr)
    row["wallS"], row["maxRssBytes"] = timing["wall_s"], timing["max_rss_bytes"]
    if proc.returncode != 0:
        row["error"] = f"exit {proc.returncode}: {cli_error_message(proc.stderr, out_dir / 'report.json')}"
        return row
    try:
        report = json.loads((out_dir / "report.json").read_text())
        manifest = burst.load_manifest(burst_dir)
    except (OSError, ValueError) as e:
        row["error"] = f"report.json or burst.json unreadable: {e}"
        return row
    summary = alignment_summary(report)
    row["medianResidual"], row["maxP90Residual"] = summary["median_residual"], summary["max_p90_residual"]
    row["totalMs"] = (report.get("timingsMs") or {}).get("total")
    row["trackedPeakBytes"] = report.get("trackedPeakBytes")
    n = _frames_used(report)
    if n is None:
        row["framesNote"] = "n/a (report lacks framesUsed)"
    else:
        row["framesUsed"], row["idealSqrtN"] = n, math.sqrt(n)
    try:
        row["noiseReduction"], row["note"], row["clippedFraction"] = _measure_noise_reduction(report, manifest, burst_dir,
                                                                                               out_dir, flat)
    except (OSError, ValueError, KeyError, IndexError) as e:
        row["error"] = f"noise reduction not measured: {e}"
    return row


def _measure_noise_reduction(report: dict, manifest: dict, burst_dir: Path, out_dir: Path, flat: bool):
    ref_index = report.get("referenceIndex")
    if not isinstance(ref_index, int):
        raise ValueError("report.json has no referenceIndex")
    entry = manifest["frames"][ref_index]
    cfa_pattern = manifest["cfa"]
    position = next(p for p in range(4) if cfa_pattern[p] == "G")
    white = float(entry["whiteLevel"])
    blacks = cfa.frame_black(entry)
    ref = cfa.split_planes(burst.read_dng(burst_dir / entry["file"]).astype(np.float64))[position] - float(blacks[position])
    # Spec 6.6: the merged DNG is normalised by the reference's white level and the mean of its four black levels.
    merged = merged_plane_dn(out_dir / "merged.dng", white, float(blacks.mean()), position)
    if ref.shape != merged.shape:
        raise ValueError(f"reference plane {ref.shape} and merged plane {merged.shape} differ")
    if flat:
        h, w = ref.shape
        ch, cw = min(512, h), min(512, w)
        y, x = (h - ch) // 2, (w - cw) // 2
        a, b = ref[y:y + ch, x:x + cw], merged[y:y + ch, x:x + cw]
        clipped = float(np.mean(b <= 0))
        m = highpass_sigma(b)
        if m <= 0:
            return None, "merged sigma is 0", clipped
        return highpass_sigma(a) / m, None, clipped
    patches = flattest_patches(ref, _noise_variance_fn(entry, position, white, float(blacks[position])), 32, 64)
    clipped = clipped_fraction(merged, patches, 64)
    value = noise_reduction(ref, merged, patches, 64)
    if value is None:
        return None, ("no flat patches" if not patches else "merged sigma is 0"), clipped
    return value, None, clipped


def _fmt(v, spec):
    return "n/a" if v is None else format(v, spec)


NOISE_REDUCTION_GATE = 1.5   # spec 12: a flat burst's noise reduction is above 1.5 with 8 frames
RESIDUAL_GATE = 2.0          # spec 12: median residual ratio at most 2


def _gate(value, ok):
    if value is None:
        return "n/a"
    return "meets gate" if ok(value) else "below gate"


def render_markdown(rows: list, calibration_label: str) -> str:
    lines = [f"Calibration: {calibration_label}", "",
             f"Gates: flat noise reduction >= {NOISE_REDUCTION_GATE}, median residual ratio <= {RESIDUAL_GATE}.", "",
             "| Burst | Frames | Noise reduction | Ideal sqrt(N) | Median residual | Max p90 residual | Wall (s) | Pipeline (ms) "
             "| Peak RSS (MB) | Tracked peak (MB) | Noise gate | Residual gate |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in rows:
        if r.get("error") and r.get("noiseReduction") is None and r.get("framesUsed") is None and not r.get("framesNote"):
            lines.append(f"| {r['burst']} | FAILED: {r['error']} | | | | | {_fmt(r.get('wallS'), '.2f')} | | | | | |")
            continue
        nr = r.get("note") or _fmt(r.get("noiseReduction"), ".2f")
        clip_biased = r.get("noiseReduction") is not None and (r.get("clippedFraction") or 0) > CLIP_FLAG
        if clip_biased:
            nr = f"{nr} (clip-biased: {round(100 * r['clippedFraction'])} % of merged samples at black)"
        if r.get("error"):
            nr = f"{nr} ({r['error']})"
        mb = lambda v: None if v is None else v / 1e6  # noqa: E731
        if not r.get("flat"):
            noise_gate = "n/a (not flat)"
        elif clip_biased:
            noise_gate = "n/a (clip-biased)"
        else:
            noise_gate = _gate(r.get("noiseReduction"), lambda v: v >= NOISE_REDUCTION_GATE)
        lines.append("| " + " | ".join([
            r["burst"] + (" (flat)" if r.get("flat") else ""), r.get("framesNote") or _fmt(r.get("framesUsed"), "d"), nr,
            _fmt(r.get("idealSqrtN"), ".2f"), _fmt(r.get("medianResidual"), ".2f"), _fmt(r.get("maxP90Residual"), ".2f"),
            _fmt(r.get("wallS"), ".2f"), _fmt(r.get("totalMs"), ".0f"), _fmt(mb(r.get("maxRssBytes")), ".0f"),
            _fmt(mb(r.get("trackedPeakBytes")), ".0f"), noise_gate,
            _gate(r.get("medianResidual"), lambda v: v <= RESIDUAL_GATE)]) + " |")
    return "\n".join(lines) + "\n"

"""The staged tuning sweep (M7 spec 9): merge strengths, then sharpening, then Night's shading strength, with a held-out check.

The rule and the grid were fixed before any data. Metrics come from pipeline-cli's final.png of each burst of session T.
"""
import dataclasses
import datetime
import hashlib
import itertools
import json
import math
import subprocess
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from . import bench_image, bench_patches, bench_resolution, bench_session, chart, colorchecker, tuned_params
from .bench_register import locate_chart, map_mm

GRID = {1: {"merge.temporalStrength": [4.0, 8.0, 16.0], "merge.spatialStrength": [0.5, 1.0, 2.0]},
        2: {"finish.sharpenAmount": [0.1, 0.2, 0.3, 0.45], "finish.sharpenSigma": [0.8, 1.0, 1.4]},
        3: {"finish.shadingStrength": [0.6, 0.8, 1.0]}}
STAGES = {"hdr": (1, 2), "night": (1, 2, 3)}
# ModeParams in pipeline/include/edgecam/pipeline.h: what a job uses when its JSON does not name the key.
BUILT_IN = {"merge.temporalStrength": 8.0, "merge.spatialStrength": 1.0, "finish.sharpenAmount": 0.3, "finish.sharpenSigma": 1.0,
            "finish.shadingStrength": 1.0}
TIE = {1: 0.2, 2: 0.005, 3: 0.2}
MIN_MTF_RATIO, MAX_ACUTANCE_LOSS, MAX_DE_RISE, MAX_OVERSHOOT, MIN_CORNER_LUMA = 0.95, 0.02, 0.5, 0.10, 0.71
HEADLINE_PATCH = 22
EPS = 1e-9  # so that a difference equal to a limit passes despite rounding
RULE = "M7 spec section 9.3"


class MeasureError(Exception):
    """This burst gives no complete set of metrics with these parameters."""


@dataclass
class BurstMetrics:
    snr_s_db: float
    mtf50_mm: float
    acutance: float
    overshoot: float
    mean_de: float
    corner_snr: float | None   # dB; None when the chart covers the corners
    corner_luma: float | None


@dataclass
class Candidate:
    overlay: dict                         # dotted key -> value, only where it differs from the default
    per_burst: dict[str, BurstMetrics]
    error: str | None = None              # why it could not be measured; such a candidate is never feasible

    def values(self, name: str) -> np.ndarray:
        return np.array([getattr(m, name) for m in self.per_burst.values()], dtype=float)  # None becomes NaN

    def mean(self, name: str) -> float:
        return float(self.values(name).mean())


def _overshoot_cap(b: Candidate) -> float:
    return max(MAX_OVERSHOOT, float(b.values("overshoot").max()))


def _mtf_ratio(c: Candidate, b: Candidate) -> float:
    return float(np.median([m.mtf50_mm / b.per_burst[k].mtf50_mm for k, m in c.per_burst.items()]))


def feasible(stage: int, c: Candidate, b: Candidate, default_shading: Candidate | None = None) -> bool:
    if c.error:
        return False
    snr_change = c.mean("snr_s_db") - b.mean("snr_s_db")
    if stage == 1:
        return _mtf_ratio(c, b) >= MIN_MTF_RATIO - EPS and c.mean("acutance") - b.mean("acutance") >= -MAX_ACUTANCE_LOSS - EPS
    if stage == 2:
        return (snr_change >= -0.5 - EPS and float(c.values("overshoot").max()) <= _overshoot_cap(b) + EPS
                and c.mean("mean_de") - b.mean("mean_de") <= MAX_DE_RISE + EPS)
    ratio = np.mean(c.values("corner_luma") / default_shading.values("corner_luma"))
    return bool(ratio >= MIN_CORNER_LUMA - EPS and snr_change >= -0.2 - EPS and math.isfinite(objective(3, c)))


def objective(stage: int, c: Candidate) -> float:
    return c.mean({1: "snr_s_db", 2: "acutance", 3: "corner_snr"}[stage])


def choose(stage: int, candidates: list[Candidate], incumbent: Candidate, defaults: dict, default_shading: Candidate | None = None) -> Candidate:
    """The best feasible objective; among ties the candidate with fewer changed keys, then the one closer to the defaults."""
    ok = [c for c in candidates if feasible(stage, c, incumbent, default_shading)]
    if not ok:
        return incumbent
    best = max(objective(stage, c) for c in ok)
    ties = [c for c in ok if objective(stage, c) >= best - TIE[stage] - EPS]
    return min(ties, key=lambda c: (len(c.overlay), sum(abs(math.log2(v / defaults[k])) for k, v in c.overlay.items())))


def accepted(final: Candidate, defaults: Candidate) -> bool:
    """Spec 9.3, on the held-out bursts."""
    return not final.error and (
        final.mean("snr_s_db") >= defaults.mean("snr_s_db") - 0.1 - EPS and _mtf_ratio(final, defaults) >= MIN_MTF_RATIO - EPS
        and final.mean("acutance") >= defaults.mean("acutance") - MAX_ACUTANCE_LOSS - EPS
        and final.mean("mean_de") <= defaults.mean("mean_de") + MAX_DE_RISE + EPS
        and bool(final.values("overshoot").max() <= _overshoot_cap(defaults) + EPS))


def held_out(chain: list[tuple[int, dict]], check) -> tuple[dict, str]:
    """chain: (stage, overlay) after each stage that changed something. check(overlay) -> accepted on the held-out bursts.
    Reverts the last changed stage until the check passes."""
    if not chain:
        return {}, "defaults kept: no stage found an improvement"
    reverted = []
    for stage, overlay in reversed(chain):
        if check(overlay):
            text = "accepted"
            if reverted:
                text += " after reverting stage" + ("s " if len(reverted) > 1 else " ") + ", ".join(map(str, reverted))
            return overlay, text
        reverted.append(stage)
    return {}, "rejected"


def changed(overlay: dict, defaults: dict) -> dict:
    return {k: v for k, v in overlay.items() if v != defaults[k]}


def stage_overlays(stage: int, base: dict, defaults: dict) -> list[dict]:
    """Every grid point of the stage on top of the earlier stages' choice."""
    keys = list(GRID[stage])
    return [changed({**base, **dict(zip(keys, point))}, defaults) for point in itertools.product(*GRID[stage].values())]


def run_mode(mode: str, defaults: dict, tuning: list[str], held: list[str], measure, progress=lambda text: None) -> dict:
    """The sweep of one mode. measure(burst name, overlay) -> BurstMetrics or MeasureError. A burst that cannot be measured with the
    defaults is left out and listed."""
    cache, excluded = {}, {}

    def metrics(name, overlay):
        key = (name, tuple(sorted(overlay.items())))
        if key not in cache:
            try:
                cache[key] = measure(name, overlay)
            except MeasureError as e:
                cache[key] = e
        return cache[key]

    def candidate(overlay, names):
        found = {n: metrics(n, overlay) for n in names}
        errors = [f"{n}: {m}" for n, m in found.items() if isinstance(m, MeasureError)]
        return Candidate(overlay, {n: m for n, m in found.items() if not isinstance(m, MeasureError)}, "; ".join(errors) or None)

    def usable(names):
        for n in names:
            m = metrics(n, {})
            if isinstance(m, MeasureError):
                excluded[n] = str(m)
        return [n for n in names if n not in excluded]

    tuning, held = usable(tuning), usable(held)
    out = {"heldOut": None, "choice": {}, "tuningBursts": tuning, "heldOutBursts": held, "excluded": excluded, "stages": []}
    if not tuning or not held:
        return {**out, "heldOut": f"not tuned: no usable {'held-out' if tuning else 'tuning'} bursts"}

    incumbent, chain = candidate({}, tuning), []
    for stage in STAGES[mode]:
        candidates = []
        for overlay in stage_overlays(stage, incumbent.overlay, defaults):
            candidates.append(candidate(overlay, tuning))
            progress(f"{mode} stage {stage}: {len(candidates)} of {math.prod(map(len, GRID[stage].values()))}")
        shading = next((c for c in candidates if "finish.shadingStrength" not in c.overlay), None) if stage == 3 else None
        chosen = choose(stage, candidates, incumbent, defaults, shading)
        out["stages"].append({"stage": stage, "choice": chosen.overlay, "candidates": [
            {**{k: c.overlay.get(k, defaults[k]) for k in GRID[stage]}, "feasible": feasible(stage, c, incumbent, shading),
             **({"error": c.error} if c.error else {f.name: c.mean(f.name) for f in dataclasses.fields(BurstMetrics)}),
             "perBurst": [{"burst": n, **dataclasses.asdict(m)} for n, m in c.per_burst.items()]} for c in candidates]})
        if chosen.overlay != incumbent.overlay:
            chain.append((stage, chosen.overlay))
        incumbent = chosen

    base = candidate({}, held)
    checks = []

    def check(overlay):
        c = candidate(overlay, held)
        checks.append({"overlay": overlay, "accepted": accepted(c, base), "error": c.error,
                       "perBurst": [{"burst": n, **dataclasses.asdict(m)} for n, m in c.per_burst.items()]})
        return checks[-1]["accepted"]

    out["choice"], out["heldOut"] = held_out(chain, check)
    out["heldOutChecks"] = [{"overlay": {}, "perBurst": [{"burst": n, **dataclasses.asdict(m)} for n, m in base.per_burst.items()]}] + checks
    return out


# ---- bursts of session T ----

def session_bursts(jobs_dir: Path, bursts_dir: Path, session_dir: Path) -> tuple[list[dict], list[str]]:
    """(HDR and Night bursts of the session, problems). A burst belongs to the setup marked before it, as in the benchmark."""
    doc = json.loads((Path(session_dir) / "session.json").read_text())
    rows = []
    for path in sorted(Path(jobs_dir).glob("*.json")):
        job = json.loads(path.read_text())
        if job["mode"] in STAGES and job["createdAtMs"] >= doc["startMs"]:
            rows.append({"datetaken": job["createdAtMs"], "job": job})
    rows.sort(key=lambda r: r["datetaken"])
    out, problems = [], []
    for row, setup in bench_session._by_marks(doc["marks"], rows):
        job = row["job"]
        folder = (job.get("input") or {}).get("folder")
        if folder is None:
            problems.append(f"{job['jobId']}: its frames were not kept (turn on Keep input burst)")
        elif not (Path(bursts_dir) / Path(folder).name / "burst.json").exists():
            problems.append(f"{job['jobId']}: burst {Path(folder).name} is not in {bursts_dir} (run tools/pull.sh --bursts)")
        elif job.get("tunedParamsVersion") != 0:
            problems.append(f"{job['jobId']}: taken with tuned params version {job.get('tunedParamsVersion')}, not 0")
        else:
            out.append({"name": Path(folder).name, "mode": job["mode"], "setup": setup, "timeMs": job["createdAtMs"],
                        "params": json.loads(job["paramsJson"])})
    return out, problems


def split(bursts: list[dict]) -> tuple[list[str], list[str], list[str]]:
    """(tuning, held-out, warnings): shots 1 and 3 of each mode and setup tune, 2 and 4 are held out, by capture time."""
    cells = {}
    for b in sorted(bursts, key=lambda b: b["timeMs"]):
        cells.setdefault((b["mode"], b["setup"]), []).append(b["name"])
    warnings = [f"{mode} at {setup}: {len(names)} bursts, not 4" for (mode, setup), names in cells.items() if len(names) != 4]
    return ([n for names in cells.values() for n in names[0::2]], [n for names in cells.values() for n in names[1::2]], warnings)


def refuse_benchmark(bursts: list[dict], benchmark_sessions: list[Path]) -> None:
    for folder in benchmark_sessions:
        doc = json.loads((Path(folder) / "session.json").read_text())
        end = max([doc["startMs"], *(m["atMs"] for m in doc["marks"]), *(i["datetaken"] for i in doc.get("images", []))])
        for b in bursts:
            if doc["startMs"] <= b["timeMs"] <= end:
                raise ValueError(f"{b['name']} was taken during benchmark session {doc['session']}: benchmark photos never tune")


def mode_defaults(bursts: list[dict], mode: str) -> dict:
    """The tunable values the mode's bursts were taken with. They must agree, or a setting was changed during the session."""
    found = [{k: float(b["params"].get(k.split(".")[0], {}).get(k.split(".")[1], BUILT_IN[k])) for k in sorted(tuned_params.ALLOWED[mode])}
             for b in bursts if b["mode"] == mode]
    if any(f != found[0] for f in found):
        raise ValueError(f"the {mode} bursts were not all taken with the same settings")
    return found[0]


# ---- measuring ----

def corners(y: np.ndarray, keep_out: list[tuple[float, float, float, float]]) -> tuple[float | None, float | None]:
    """(SNR in dB, luminance), means over the picture's four corner regions of 10% by 10% without the keep_out boxes. A plane is
    taken out of each region first, because the light falling off towards the corner is not noise."""
    h, w = y.shape
    ch, cw = h // 10, w // 10
    snr, luma = [], []
    for y0, x0 in itertools.product((0, h - ch), (0, w - cw)):
        rows, cols = np.mgrid[y0:y0 + ch, x0:x0 + cw]
        free = np.ones(rows.shape, bool)
        for bx0, by0, bx1, by1 in keep_out:
            free &= ~((cols >= bx0) & (cols <= bx1) & (rows >= by0) & (rows <= by1))
        if free.sum() < free.size / 2:
            continue
        v, r, c = y[rows[free], cols[free]].astype(np.float64), rows[free] - y0 - ch / 2, cols[free] - x0 - cw / 2
        a = np.column_stack([np.ones(v.size), r, c])
        sigma = (v - a @ np.linalg.lstsq(a, v, rcond=None)[0]).std()
        if v.mean() > 0 and sigma > 0:
            snr.append(20 * math.log10(v.mean() / sigma))
            luma.append(v.mean())
    return (float(np.mean(snr)), float(np.mean(luma))) if snr else (None, None)


class Measurer:
    """Runs pipeline-cli and measures final.png. The chart and the ColorChecker are located once per burst, with the defaults, so
    that a candidate cannot win by a slightly different fit."""

    def __init__(self, cli: Path, calibration: Path, bursts_dir: Path, work: Path):
        self.cli, self.calibration, self.bursts_dir, self.work = Path(cli), Path(calibration), Path(bursts_dir), Path(work)
        self.pipeline_version = None
        self._fits = {}

    def _run(self, name: str, params: dict) -> Path:
        out = self.work / name
        out.mkdir(parents=True, exist_ok=True)
        for old in ("final.png", "report.json"):
            (out / old).unlink(missing_ok=True)
        r = subprocess.run([str(self.cli), str(self.bursts_dir / name), "--out", str(out), "--calibration", str(self.calibration), "--no-dng",
                            "--params", json.dumps(params)], capture_output=True, text=True)
        if r.returncode in (2, 4):  # the arguments or the calibration are wrong: no burst would work
            raise RuntimeError(f"pipeline-cli: {r.stderr.strip()}")
        if r.returncode:
            raise MeasureError(f"pipeline-cli exit {r.returncode}: {r.stderr.strip()}")
        self.pipeline_version = json.loads((out / "report.json").read_text())["pipelineVersion"]
        return out / "final.png"

    def measure(self, name: str, params: dict) -> BurstMetrics:
        img = bench_image.load(self._run(name, params))
        y = bench_image.luminance(img)
        if name not in self._fits:
            fit = locate_chart(y)
            if fit is None:
                raise MeasureError("chart not found")
            try:
                self._fits[name] = fit, colorchecker.detect(img)
            except colorchecker.CheckerError as e:
                raise MeasureError(str(e)) from e
        fit, checker = self._fits[name]
        res = bench_resolution.chart_resolution(y, fit, fit.px_per_mm)
        if res["mtf50Mm"] is None or res["acutance"] is None:
            raise MeasureError("the chart is too blurred or noisy to measure")
        patches = colorchecker.sample(img, checker)
        snr = next(r for r in bench_patches.grey_snr(patches) if r["patch"] == HEADLINE_PATCH).get("snrSDb")
        if snr is None:
            raise MeasureError(f"patch {HEADLINE_PATCH} is crushed to black")
        w, h = chart.CHART_MM
        boxes = [np.asarray(p) for p in (map_mm(fit, [(0, 0), (w, 0), (w, h), (0, h)]), checker.centres)]
        margin = [0, checker.pitch_px]
        keep_out = [(*(p.min(axis=0) - m), *(p.max(axis=0) + m)) for p, m in zip(boxes, margin)]
        return BurstMetrics(snr, res["mtf50Mm"], res["acutance"], res["overshootMax"],
                            bench_patches.delta_e(patches, img.space, "exposure")["meanDe"], *corners(y, keep_out))


# ---- the new file ----

def inputs_sha256(names: list[str], bursts_dir: Path) -> str:
    digest = hashlib.sha256()
    for name in sorted(names):
        digest.update(name.encode() + b"\0" + (Path(bursts_dir) / name / "burst.json").read_bytes())
    return digest.hexdigest()


def tuned_document(old: dict, results: dict[str, dict], pipeline_version: str | None, bursts_dir: Path) -> dict:
    tuning = sorted(n for r in results.values() for n in r["tuningBursts"])
    held = sorted(n for r in results.values() for n in r["heldOutBursts"])
    doc = {"schemaVersion": tuned_params.SCHEMA_VERSION, "version": old["version"] + 1,
           "createdAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "rule": RULE,
           "pipelineVersion": pipeline_version, "inputsSha256": inputs_sha256(tuning + held, bursts_dir), "tuningBursts": tuning,
           "heldOutBursts": held, "heldOut": {mode: r["heldOut"] for mode, r in results.items()},
           "modes": {mode: tuned_params.nest(r["choice"]) for mode, r in results.items() if r["choice"]}}
    tuned_params.validate(doc)
    return doc

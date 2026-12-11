"""Writes small synthetic calibration runs (test helper): calibration_run.json plus burst folders of DNG-like files.

Signal model per set: black + level * (white - black) * (1 - vignette_k * rho^2) + hot pixel excess, with temporal noise
of variance a * s + b (a, b per ISO, same for all channels). The generator subtracts 1/12 DN^2 before rounding, because
rounding a signal with a fixed fractional offset (added below) adds that much (Sheppard), so the stored frames have
the requested variance. The HAL noise profile reports the truth divided by `hal_ratio`, so the PC measures `hal_ratio`.
"""
import json
from pathlib import Path

import numpy as np
import tifffile

WHITE, BLACK = 1023, 64
HAL_MAP_W, HAL_MAP_H = 17, 13
PATTERNS_NOTE = "all four channels share a, b and the vignette"


def _rho2(w, h):
    y, x = np.mgrid[0:h, 0:w].astype(np.float64)
    return ((x - (w - 1) / 2) ** 2 + (y - (h - 1) / 2) ** 2) / (((w - 1) / 2) ** 2 + ((h - 1) / 2) ** 2)


def write_dng(path, frame, cfa="GBRG"):
    tifffile.imwrite(path, frame.astype(np.uint16), photometric="cfa",
                     extratags=[(33421, 3, 2, (2, 2), True), (33422, 1, 4, bytes(["RGB".index(c) for c in cfa]), True)])


def write_burst_folder(folder, frames, iso, exposure_ns, cfa="GBRG", white=WHITE, black=BLACK, noise_profile=(0.0, 0.0),
                       hot_pixel_mode=0, hal_gain=None, model="synthetic phone", camera_id="0"):
    """Shared synthetic burst writer: frames (n, H, W) uint16 as DNG-like files plus burst.json.
    noise_profile is the HAL (S, O) pair per channel (variance = S * signal + O on the 0..1 scale)."""
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    n, h, w = frames.shape
    s, o = noise_profile
    entries = []
    for i in range(n):
        write_dng(folder / f"frame_{i:02d}.dng", frames[i], cfa)
        entry = {"file": f"frame_{i:02d}.dng", "complete": True, "dropped": False,
                 "sensorTimestampNs": 1_000_000_000 + i * 33_333_333, "neutralPoint": [1.0, 1.0, 1.0],
                 "colorTransform": [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0], "exposureTimeNs": int(exposure_ns),
                 "iso": int(iso), "noiseProfile": [s, o] * 4, "blackLevel": [black] * 4,
                 "dynamicBlackLevel": [float(black)] * 4, "whiteLevel": white, "dynamicWhiteLevel": white}
        if hal_gain is not None:
            entry["shadingFile"] = f"shading_{i:02d}.bin"
            hal_gain.astype("<f4").tofile(folder / entry["shadingFile"])
        entries.append(entry)
    manifest = {"schemaVersion": 1, "appVersion": "synthetic", "model": model, "buildFingerprint": "synthetic/fingerprint",
                "cameraId": camera_id, "captureFormat": "RAW16", "width": w, "height": h, "cfa": cfa,
                "requested": {"frameCount": n, "exposureTimeNs": int(exposure_ns), "iso": int(iso), "hotPixelMode": hot_pixel_mode},
                "frames": entries}
    (folder / "burst.json").write_text(json.dumps(manifest))


def write_burst(folder, frames, iso, exposure_ns, cfa="GBRG", noise_a=0.0, noise_b=0.0, hal_ratio=1.0,
                hot_pixel_mode=0, hal_gain=None):
    """frames: (n, H, W) uint16. noise_a/b are the true model; the manifest profile is that divided by hal_ratio."""
    rng_ = WHITE - BLACK
    write_burst_folder(folder, frames, iso, exposure_ns, cfa, WHITE, BLACK,
                       (noise_a / rng_ / hal_ratio, noise_b / (rng_ * rng_) / hal_ratio), hot_pixel_mode, hal_gain)


def add_constant_flat(run_dir, run_manifest, iso, value, frames=2, exposure_ns=10_000_000):
    """Append a flat set whose frames are constant `value` DN (in place; the caller saves run_manifest)."""
    run_dir = Path(run_dir)
    cfa = run_manifest.get("cfa", "GBRG")
    h, w = run_manifest["frameSize"]["height"], run_manifest["frameSize"]["width"]
    name = f"const_{iso}"
    write_burst(run_dir / "bursts" / name, np.full((frames, h, w), value, dtype=np.uint16), iso, exposure_ns, cfa)
    run_manifest["steps"]["flatField"]["evidence"]["sets"].append(_set("flat", iso, exposure_ns, name, 0.40, frames, "ok"))


def _set(kind, iso, exposure_ns, folder, target, frames, status, hot_pixel_mode=0):
    return {"kind": kind, "iso": iso, "exposureNs": int(exposure_ns), "route": "standard", "targetFraction": target,
            "measuredFraction": target, "hotPixelMode": hot_pixel_mode, "folder": folder, "framesRequested": frames,
            "framesSaved": frames, "status": status, "reason": None}


def write_synthetic_run(root: Path, truth: dict, width: int = 1024, height: int = 768) -> Path:
    """truth: cfa, isos, a, b, vignette_k, hal_corner_gain, hot [(x, y, offset, rate)], ladder_exposures_ns,
    hq_suppresses. Optional: hal_ratio (default 0.5), flat_levels (0.15, 0.40, 0.75), frames_per_dark (4),
    frames_per_flat (4), frames_per_ladder (6), seed (7). Hot pixel excess is (offset + rate * t_seconds) * iso / 100 DN.
    The default size gives 16 x 12 blocks of 32 x 32 plane pixels per plane per set."""
    root = Path(root)
    run = root / "synthetic_run"
    cfa = truth.get("cfa", "GBRG")
    isos, a_list, b_list = truth["isos"], truth["a"], truth["b"]
    vk, hal_corner = truth["vignette_k"], truth["hal_corner_gain"]
    hal_ratio = truth.get("hal_ratio", 0.5)
    levels = truth.get("flat_levels", (0.15, 0.40, 0.75))
    n_dark, n_flat, n_ladder = truth.get("frames_per_dark", 4), truth.get("frames_per_flat", 4), truth.get("frames_per_ladder", 6)
    rng = np.random.default_rng(truth.get("seed", 7))
    fpn = rng.uniform(-0.5, 0.5, size=(height, width))  # fixed fractional offsets (dither for the rounding)
    vignette = 1 - vk * _rho2(width, height)
    hal_gain = np.broadcast_to((1 + (hal_corner - 1) * _rho2(HAL_MAP_W, HAL_MAP_H))[..., None], (HAL_MAP_H, HAL_MAP_W, 4)).copy()
    counter = [0]

    def frames_for(iso, exposure_ns, level, n, hot_on=True):
        i = isos.index(iso)
        a, b = a_list[i], b_list[i]
        signal = level * (WHITE - BLACK) * vignette if level else np.zeros((height, width))
        mean = BLACK + signal + fpn
        if hot_on:
            for x, y, off, rate in truth.get("hot", []):
                mean[y, x] += (off + rate * exposure_ns / 1e9) * iso / 100.0
        sigma = np.sqrt(np.maximum(a * (mean - BLACK - fpn).clip(0) + b - 1.0 / 12.0, 0.0))
        out = np.empty((n, height, width), dtype=np.uint16)
        for k in range(n):
            out[k] = np.clip(np.rint(mean + rng.normal(size=mean.shape) * sigma), 0, WHITE)
        return out

    def burst_set(kind, iso, exposure_ns, level, n, status="ok", target=None, hq=False, hot_on=True):
        counter[0] += 1
        name = f"burst_{counter[0]:03d}"
        frames = frames_for(iso, exposure_ns, level, n, hot_on)
        i = isos.index(iso)
        write_burst(run / "bursts" / name, frames, iso, exposure_ns, cfa, a_list[i], b_list[i], hal_ratio,
                    2 if hq else 0, hal_gain if kind == "flat" else None)
        return _set(kind, iso, exposure_ns, name, target, n, status, 2 if hq else 0)

    run.mkdir(parents=True, exist_ok=True)
    steps = {"darkNoise": {"evidence": {"sets": [burst_set("dark", iso, 10_000_000, 0, n_dark) for iso in isos]}}}
    ladder = truth.get("ladder_exposures_ns", [])
    if ladder:
        sets = [burst_set("ladder", iso, e, 0, n_ladder) for iso in isos for e in ladder]
        if truth.get("hq", True):
            hq_iso = isos[-1]
            sets.append(burst_set("darkHq", hq_iso, ladder[-1], 0, n_ladder, hq=True, hot_on=not truth["hq_suppresses"]))
        steps["darkLadder"] = {"evidence": {"sets": sets}}
    flats = []
    for iso in isos:
        for level in levels:
            exposure = int(10_000_000 * level / 0.4)
            flats.append(burst_set("flat", iso, exposure, level, n_flat, target=level))
    steps["flatField"] = {"evidence": {"sets": flats}}
    manifest = {"schemaVersion": 1, "runId": "synthetic", "cameraId": "0", "appVersion": "synthetic", "model": "synthetic phone",
                "buildFingerprint": "synthetic/fingerprint", "createdAt": "2026-12-11T00:00:00Z", "cfa": cfa,
                "frameSize": {"width": width, "height": height}, "steps": steps}
    (run / "calibration_run.json").write_text(json.dumps(manifest, indent=2))
    return run

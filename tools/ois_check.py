"""ois_check.py <profile.json> <bursts root>

Compares the image shift over frame gaps of 1, 3 and 5 frames with the gyro for each configuration named in the ois evidence
(three bursts pooled), and writes the `ois` result to profile_overrides.json beside the profile (spec 4.7).
The verdict comes from the default configuration; the OIS-on-requested configuration is recorded for comparison, and
skipped (with the phone's error, if any) when the phone captured no bursts for it.
"""
import json
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst  # noqa: E402
from edgecam_tools.overrides import write_overrides  # noqa: E402
from edgecam_tools.shift import MIN_PEAK_SHARPNESS, estimate_shift_quality, fit_slope, ois_verdict, predicted_shifts  # noqa: E402

CROP = 1024
GAPS = (1, 3, 5)
GREEN_PLANES = {"RGGB": 1, "GRBG": 0, "GBRG": 0, "BGGR": 1}  # first green in planes() order (0,0), (0,1), (1,0), (1,1)
PIXEL_ARRAY_KEY = "android.sensor.info.pixelArraySize"


def _green_crop(path: Path, cfa: str) -> np.ndarray:
    frame = burst.read_dng(path)
    h, w = frame.shape
    plane = burst.planes(frame, 0, 0, w, h)[GREEN_PLANES.get(cfa, 1)].astype(np.float64)
    ph, pw = plane.shape
    size = min(CROP, ph, pw)
    y, x = (ph - size) // 2, (pw - size) // 2
    return plane[y:y + size, x:x + size]


def analyse_images(images: list, times: list, gyro: list, focal_px: float, gaps=GAPS) -> dict:
    """{gap: (measured, predicted, rejected)} for frame i -> i+gap. measured has shape (pairs, 2) in full-resolution
    pixels and is NaN for rejected pairs (degenerate estimate or correlation peak below MIN_PEAK_SHARPNESS)."""
    out = {}
    for gap in gaps:
        predicted = predicted_shifts(gyro, times, focal_px, gap)
        measured = np.full((len(predicted), 2), np.nan)
        rejected = 0
        for i in range(len(predicted)):
            dx, dy, sharpness = estimate_shift_quality(images[i], images[i + gap])
            if np.isfinite(dx) and np.isfinite(dy) and sharpness >= MIN_PEAK_SHARPNESS:
                # A green plane has half the resolution of the frame, so its shifts are scaled by 2 to full-resolution pixels.
                measured[i] = (2.0 * dx, 2.0 * dy)
            else:
                rejected += 1
        out[gap] = (measured, predicted, rejected)
    return out


def analyse_burst(folder: Path, focal_px: float) -> dict:
    manifest = burst.load_manifest(folder)
    frames = [f for f in manifest["frames"] if f.get("file")]
    times = [f["sensorTimestampNs"] + (f.get("exposureTimeNs") or 0) / 2 for f in frames]
    images = [_green_crop(folder / f["file"], manifest.get("cfa", "RGGB")) for f in frames]
    return analyse_images(images, times, manifest.get("gyro", []), focal_px)


def _rms(a: np.ndarray) -> float:
    return float(np.sqrt(np.mean(a * a))) if a.size else 0.0


def _stats(measured: np.ndarray, predicted: np.ndarray) -> dict:
    slope, r2 = fit_slope(measured, predicted) if len(predicted) else (0.0, 0.0)
    m_rms, p_rms = _rms(measured), _rms(predicted)
    return {"slope": slope, "rSquared": r2, "predictedRmsPx": p_rms, "measuredRmsPx": m_rms,
            "rmsRatio": m_rms / p_rms if p_rms > 0 else float("nan"), "pairs": int(len(predicted))}


def summarise(per_gap: dict) -> dict:
    """Pool {gap: (measured, predicted, rejected)} over gaps; rejected (NaN) pairs are dropped and counted."""
    pooled_m, pooled_p, gaps, rejected_total = [], [], {}, 0
    for gap, (m, p, rejected) in per_gap.items():
        m, p = np.asarray(m).reshape(-1, 2), np.asarray(p).reshape(-1, 2)
        keep = np.isfinite(m).all(axis=1)
        m, p = m[keep], p[keep]
        pooled_m.append(m)
        pooled_p.append(p)
        rejected_total += rejected
        gaps[str(gap)] = {**_stats(m, p), "rejectedPairs": int(rejected)}
    m = np.concatenate(pooled_m) if pooled_m else np.zeros((0, 2))
    p = np.concatenate(pooled_p) if pooled_p else np.zeros((0, 2))
    return {**_stats(m, p), "rejectedPairs": int(rejected_total), "gaps": gaps}


def analyse_configuration(folders: list, root: Path, focal_px_array: float, pixel_array_width) -> dict:
    merged = {}
    for name in folders:
        manifest = burst.load_manifest(root / name)
        scale = manifest["width"] / pixel_array_width if pixel_array_width else 1.0
        for gap, (m, p, rejected) in analyse_burst(root / name, focal_px_array * scale).items():
            old = merged.get(gap)
            merged[gap] = (m, p, rejected) if old is None else (
                np.concatenate([old[0], m]), np.concatenate([old[1], p]), old[2] + rejected)
    return summarise(merged)


def find_ois(profile: dict) -> list:
    return [
        (camera_id, camera["tests"]["ois"]["evidence"])
        for camera_id, camera in profile.get("cameras", {}).items()
        if camera.get("tests", {}).get("ois", {}).get("evidence", {}).get("default")
    ]


def main(argv: list) -> int:
    if len(argv) != 2:
        print("usage: ois_check.py <profile.json> <bursts root>")
        return 2
    profile_path, root = Path(argv[0]), Path(argv[1])
    profile = json.loads(profile_path.read_text())
    found = find_ois(profile)
    if not found:
        print("no ois evidence with burst folders in the profile")
        return 1
    results = {}
    for camera_id, evidence in found:
        advertised = profile["cameras"][camera_id].get("advertised", {})
        size = advertised.get(PIXEL_ARRAY_KEY)
        width = size[0] if isinstance(size, list) and size else None
        if not width:
            print(f"warning: no {PIXEL_ARRAY_KEY} for camera {camera_id}; using focalLengthPx unscaled")
        focal = float(evidence["focalLengthPx"])
        default = analyse_configuration(evidence["default"], root, focal, width)
        verdict, reason = ois_verdict(default["slope"], default["rSquared"], default["predictedRmsPx"], default["rmsRatio"], default["pairs"])
        on_folders = evidence.get("oisOnRequested") or []
        if on_folders:
            on = analyse_configuration(on_folders, root, focal, width)
            on_verdict, _ = ois_verdict(on["slope"], on["rSquared"], on["predictedRmsPx"], on["rmsRatio"], on["pairs"])
            configuration = {"oisOnRequestedVerdict": on_verdict}
            on_text = f"oisOnRequested {on} -> {on_verdict}"
        else:
            # The phone captured no OIS-on bursts (the request failed); the verdict comes from the default bursts anyway.
            on = {"skipped": "no bursts"}
            error = evidence.get("oisOnRequestedError")
            if error:
                on["error"] = error
            configuration = {}
            on_text = "oisOnRequested skipped: no bursts" + (f" (phone error: {error})" if error else "")
        result = {
            "verdict": verdict,
            "evidence": {"default": default, "oisOnRequested": on},
            "configuration": configuration,
        }
        if reason:
            result["reason"] = reason
        print(f"camera {camera_id}: ois {verdict} ({reason or 'ok'}); default {default}; {on_text}")
        write_overrides(profile_path.parent / "profile_overrides.json", profile["buildFingerprint"], camera_id, {"ois": result})
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

"""make_m4_motion_fixture.py --out DIR [--stride 4] [--crop 2048x1536] [--focal-px F] <burst folder> [...]

Writes central crops of every stride-th frame of each burst (little-endian uint16, row-major) plus fixture.json with, per
frame pair, the shift measured on the first green CFA plane and the gyro speed (used by MotionMeterRealDataTest, spec 6.1).
"""
import argparse
import json
import math
import os
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst  # noqa: E402
from edgecam_tools.shift import MIN_PEAK_SHARPNESS, estimate_shift_quality  # noqa: E402

GREEN_PLANES = {"RGGB": 1, "GRBG": 0, "GBRG": 0, "BGGR": 1}  # first green in planes() order


def profile_focal_px(data: Path, camera_id: str):
    path = data / "profile" / "device_profile.json"
    if not path.exists():
        return None
    camera = json.loads(path.read_text()).get("cameras", {}).get(camera_id, {})
    value = camera.get("tests", {}).get("ois", {}).get("evidence", {}).get("focalLengthPx")
    return float(value) if isinstance(value, (int, float)) and value > 0 else None


def crop_origin(width: int, height: int, cw: int, ch: int) -> tuple:
    return ((width - cw) // 2) & ~1, ((height - ch) // 2) & ~1


def gyro_speed(gyro: list, t_from: float, t_to: float, focal_px: float):
    v = [focal_px * math.hypot(s["x"], s["y"]) for s in gyro if t_from <= s["timestampNs"] <= t_to]
    return sum(v) / len(v) if v else None


def process(folder: Path, out: Path, stride: int, crop: tuple, focal_arg, data: Path) -> dict:
    manifest = burst.load_manifest(folder)
    focal_px = focal_arg if focal_arg is not None else profile_focal_px(data, str(manifest.get("cameraId", "0")))
    cfa = manifest.get("cfa", "RGGB")
    frames = [(i, f) for i, f in enumerate(manifest["frames"]) if f.get("file") and (folder / f["file"]).exists()]
    chosen = [(i, f) for i, f in frames if i % stride == 0]
    cw, ch = crop
    dest = out / folder.name
    dest.mkdir(parents=True, exist_ok=True)
    entries, greens, times = [], [], []
    t0 = chosen[0][1]["sensorTimestampNs"] if chosen else 0
    x0 = y0 = 0
    for i, f in chosen:
        raw = burst.read_dng(folder / f["file"])
        h, w = raw.shape
        x0, y0 = crop_origin(w, h, cw, ch)
        piece = np.ascontiguousarray(raw[y0:y0 + ch, x0:x0 + cw])
        piece.astype("<u2").tofile(dest / f"{i}.u16")
        greens.append(burst.planes(piece, 0, 0, piece.shape[1], piece.shape[0])[GREEN_PLANES.get(cfa, 1)].astype(np.float64))
        exposure = f.get("exposureTimeNs") or 0
        times.append(f["sensorTimestampNs"] + exposure / 2)
        entries.append({"index": i, "file": f"{i}.u16", "timestampNs": int(f["sensorTimestampNs"] - t0), "exposureNs": int(exposure)})
    pairs = []
    gyro = manifest.get("gyro", [])
    for k in range(len(chosen) - 1):
        dt_s = (times[k + 1] - times[k]) / 1e9
        dx, dy, sharp = estimate_shift_quality(greens[k], greens[k + 1])
        measured = None
        if np.isfinite(dx) and np.isfinite(dy) and sharp >= MIN_PEAK_SHARPNESS and dt_s > 0:
            measured = float(2.0 * math.hypot(dx, dy) / dt_s)
        pairs.append({"from": chosen[k][0], "to": chosen[k + 1][0], "measuredPxPerS": measured,
                      "gyroPxPerS": gyro_speed(gyro, times[k], times[k + 1], focal_px)})
    first = chosen[0][1] if chosen else {}
    return {"name": folder.name, "focalPx": focal_px, "width": min(cw, manifest["width"]), "height": min(ch, manifest["height"]),
            "black": [float(v) for v in first.get("dynamicBlackLevel", first.get("blackLevel", [0, 0, 0, 0]))],
            "frames": entries, "pairs": pairs}


def main(argv: list) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--stride", type=int, default=4)
    ap.add_argument("--crop", default="2048x1536")
    ap.add_argument("--focal-px", type=float)
    ap.add_argument("bursts", nargs="+")
    args = ap.parse_args(argv)
    data = Path(os.environ.get("EDGECAM_DATA", str(Path.home() / "EdgeCamData")))
    focal = args.focal_px
    if focal is None:
        cameras = {str(burst.load_manifest(Path(b)).get("cameraId", "0")) for b in args.bursts}
        if any(profile_focal_px(data, c) is None for c in cameras):
            print("no --focal-px and no focalLengthPx for the burst's camera in $EDGECAM_DATA/profile/device_profile.json")
            return 2
    cw, ch = (int(v) for v in args.crop.lower().split("x"))
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    bursts = [process(Path(b), out, args.stride, (cw, ch), focal, data) for b in args.bursts]
    (out / "fixture.json").write_text(json.dumps(
        {"focalPx": focal if focal is not None else bursts[0]["focalPx"], "crop": [cw, ch], "stride": args.stride, "bursts": bursts}, indent=1, allow_nan=False))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

"""m1_report.py <store camera folder> --out <md> [--plots <dir>]   (spec section 7.2)

The binned points are not stored; with --bursts (M0 bursts, needs the device profile) or --runs they are recomputed
with calibrate.binned_points and drawn beside the fits. Without them the plots show the fitted lines only."""
import argparse
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import calibrate  # noqa: E402
from edgecam_tools import calib_store, m1_report_render  # noqa: E402


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("camera_dir", type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--plots", type=Path)
    ap.add_argument("--bursts", type=Path, help="M0 bursts root: recompute binned points from it")
    ap.add_argument("--profile", type=Path, help="device_profile.json for --bursts (default $EDGECAM_DATA/profile/device_profile.json)")
    ap.add_argument("--runs", nargs="+", type=Path, help="calibration run folders: recompute binned points from them")
    args = ap.parse_args(argv)
    if args.bursts and args.runs:
        ap.error("give --bursts or --runs, not both")
    doc, hot, gains = calib_store.read_store(args.camera_dir)
    binned = None
    if args.runs:
        _, sets, _ = calibrate.sets_from_runs(args.runs)
        binned = calibrate.binned_points(sets)
    elif args.bursts:
        profile_path = args.profile or Path(os.environ.get("EDGECAM_DATA", Path.home() / "EdgeCamData")) / "profile" / "device_profile.json"
        sets = calibrate.sets_from_m0(json.loads(profile_path.read_text()), args.bursts, doc["cameraId"])
        binned = calibrate.binned_points(sets)
    rel = None
    if args.plots:
        m1_report_render.plots(doc, hot, gains, args.plots, binned)
        rel = os.path.relpath(args.plots, args.out.parent)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(m1_report_render.render(doc, hot, rel))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

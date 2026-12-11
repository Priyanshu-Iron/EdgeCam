"""Run pipeline-cli on bursts and write the evaluation table (M2 spec section 10).

evaluate_pipeline.py --cli <pipeline-cli> --out <dir> --report <md> (--calibration <camera folder> | --no-calibration)
                     [--flat <folder>]... [--append-section <title>] [--max-frames N] [--params <json file>] <burst folder> [...]
A burst is a flat field when its folder name is in the device profile's rawIsClean evidence flatBursts
($EDGECAM_DATA/profile/device_profile.json) or when --flat names it. Exit 0 only when every burst ran.
"""
import argparse
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import metrics  # noqa: E402


def profile_flat_names() -> set:
    data = os.environ.get("EDGECAM_DATA")
    path = Path(data) / "profile" / "device_profile.json" if data else None
    if path is None or not path.is_file():
        return set()
    try:
        profile = json.loads(path.read_text())
    except (OSError, ValueError):
        return set()
    names = set()
    cameras = profile.get("cameras") or {}
    for camera in (cameras.values() if isinstance(cameras, dict) else cameras):
        evidence = ((camera.get("tests") or {}).get("rawIsClean") or {}).get("evidence") or {}
        names.update(Path(n).name for n in evidence.get("flatBursts") or [])
    return names


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cli", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--report", required=True, type=Path)
    group = ap.add_mutually_exclusive_group(required=True)
    group.add_argument("--calibration", type=Path)
    group.add_argument("--no-calibration", action="store_true")
    ap.add_argument("--flat", action="append", default=[], type=Path)
    ap.add_argument("--append-section", metavar="TITLE")
    ap.add_argument("--max-frames", type=int, default=15)
    ap.add_argument("--params", type=Path)
    ap.add_argument("bursts", nargs="+", type=Path)
    args = ap.parse_args(argv)

    flat_names = profile_flat_names() | {p.name for p in args.flat}
    rows = []
    for folder in args.bursts:
        row = metrics.evaluate_burst(args.cli, folder, args.calibration, args.out / f"{folder.resolve().parent.name}_{folder.name}", args.max_frames,
                                     flat=folder.name in flat_names, params=args.params)
        rows.append(row)
        print(f"{folder.name}: " + (f"FAILED {row['error']}" if row["error"] else
                                    f"noise reduction {row['noiseReduction']}"), file=sys.stderr)
    label = str(args.calibration) if args.calibration else "none"
    table = metrics.render_markdown(rows, label)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    if args.append_section:
        existing = args.report.read_text() if args.report.exists() else ""
        args.report.write_text(existing.rstrip("\n") + (f"\n\n## {args.append_section}\n\n" if existing else f"## {args.append_section}\n\n") + table)
    else:
        args.report.write_text(table)
    return 0 if all(r["error"] is None and not r["framesNote"] for r in rows) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

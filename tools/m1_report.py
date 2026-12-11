"""m1_report.py <store camera folder> --out <md> [--plots <dir>]   (spec section 7.2)

Plots show the fitted lines only: the binned points are not stored, so they are not drawn."""
import argparse
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import calib_store, m1_report_render  # noqa: E402


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("camera_dir", type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--plots", type=Path)
    args = ap.parse_args(argv)
    doc, hot, gains = calib_store.read_store(args.camera_dir)
    rel = None
    if args.plots:
        m1_report_render.plots(doc, hot, gains, args.plots)
        rel = os.path.relpath(args.plots, args.out.parent)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(m1_report_render.render(doc, hot, rel))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

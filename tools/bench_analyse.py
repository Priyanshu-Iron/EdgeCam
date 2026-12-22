"""Analyse benchmark sessions into bench.json (M7 spec 7, 11).

bench_analyse.py --sessions DIR... --jobs DIR --tuned pipeline/params/tuned/tuned_params.json --out DIR --json FILE
                 [--review FILE] [--fiducials IMAGE=x1,y1,...]... [--checker-corners IMAGE=x1,y1,...]...
--review is the file blind_review.py collect wrote. Points given by hand are full-resolution px of the upright picture: --fiducials the
four corner marks as they lie in the picture (top left, top right, bottom left, bottom right; for the wedge scene the left sheet's, then
the right one's), --checker-corners the centres of patches 1, 6, 19 and 24.
Exit 0 ok, 2 usage, 3 when an EdgeCam picture was not taken with the tuned file's version.
"""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import bench_analysis  # noqa: E402


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--sessions", nargs="+", required=True, type=Path)
    ap.add_argument("--jobs", required=True, type=Path)
    ap.add_argument("--tuned", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--json", required=True, type=Path)
    ap.add_argument("--review", type=Path)
    ap.add_argument("--fiducials", action="append", default=[])
    ap.add_argument("--checker-corners", action="append", default=[])
    args = ap.parse_args(argv)
    try:
        overrides = {"fiducials": dict(map(bench_analysis.parse_points, args.fiducials)),
                     "checkerCorners": dict(map(bench_analysis.parse_points, args.checker_corners))}
        review = json.loads(args.review.read_text()) if args.review else None
        problem = bench_analysis.check_tuned_version(args.sessions, args.jobs, args.tuned)
        if problem:
            print(problem, file=sys.stderr)
            return 3
        bench = bench_analysis.analyse_sessions(args.sessions, args.out, overrides, review, args.tuned, jobs_dir=args.jobs)
    except (OSError, ValueError) as e:
        print(e, file=sys.stderr)
        return 2
    args.json.parent.mkdir(parents=True, exist_ok=True)
    args.json.write_text(json.dumps(bench, indent=2, allow_nan=False) + "\n")
    print(f"{len(bench['images'])} photos, {len(bench['notAnalysed'])} not analysed; success criterion {bench['success']['verdict']} -> {args.json}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

"""m3_report.py --jobs DIR --report FILE.md [--notes FILE]   (M3 spec sections 7 and 9; D10 verdict)"""
import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import m3_timing  # noqa: E402


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jobs", required=True, type=Path)
    ap.add_argument("--report", required=True, type=Path)
    ap.add_argument("--notes", type=Path)
    args = ap.parse_args(argv)
    if not args.jobs.is_dir():
        print(f"no such folder: {args.jobs}", file=sys.stderr)
        return 2
    jobs, skipped = m3_timing.load_jobs_with_skipped(args.jobs)
    by_path = {}
    for j in jobs:
        by_path.setdefault(j.get("hotPath", "unknown"), []).append(j)
    summaries = {p: m3_timing.summarise(js, p) for p, js in sorted(by_path.items())}

    def shots(path):
        js = [j for j in by_path.get(path, []) if j.get("state") != "failed"]
        return [v for v in (m3_timing.durations_ms(j)["shutter_to_saved"] for j in js) if v is not None]

    verdict = m3_timing.hot_path_verdict(shots("memory"), shots("folder"))
    notes = args.notes.read_text() if args.notes else None
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(m3_timing.render(args.jobs, summaries, verdict, notes, jobs, skipped))
    print(f"verdict: {verdict[0]}; report -> {args.report}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

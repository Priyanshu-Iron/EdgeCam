"""m3_report.py --jobs DIR --report FILE.md [--notes FILE]   (M3 spec sections 7 and 9; D10 verdict)"""
import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import m3_timing  # noqa: E402


SETTINGS = Path(__file__).resolve().parents[1] / "core/src/main/kotlin/com/edgecam/core/hdr/HdrSettings.kt"


def default_hot_path(by_path):
    try:
        m = re.search(r"DEFAULT_HOT_PATH\s*=\s*HotPath\.(\w+)", SETTINGS.read_text())
    except OSError:
        m = None
    if m:
        return m.group(1).lower()
    return next(iter(by_path)) if len(by_path) == 1 else "memory"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jobs", required=True, type=Path)
    ap.add_argument("--report", required=True, type=Path)
    ap.add_argument("--notes", type=Path)
    ap.add_argument("--default-path", choices=("memory", "folder"),
                    help="path the umbrella budgets apply to (default: HdrSettings.DEFAULT_HOT_PATH, else the only path in the records)")
    args = ap.parse_args(argv)
    if not args.jobs.is_dir():
        print(f"no such folder: {args.jobs}", file=sys.stderr)
        return 2
    jobs, skipped = m3_timing.load_jobs_with_skipped(args.jobs)
    by_path = {}
    for j in jobs:
        by_path.setdefault(j.get("hotPath", "unknown"), []).append(j)
    ctx = m3_timing.queue_context(jobs)
    summaries = {p: m3_timing.summarise(js, p, ctx) for p, js in sorted(by_path.items())}
    default_path = args.default_path or default_hot_path(by_path)

    def shots(path):
        js = [j for j in by_path.get(path, []) if j.get("state") == "done"]
        return [v for v in (m3_timing.durations_ms(j)["shutter_to_saved"] for j in js) if v is not None]

    verdict = m3_timing.hot_path_verdict(shots("memory"), shots("folder"))
    notes = args.notes.read_text() if args.notes else None
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(m3_timing.render(args.jobs, summaries, verdict, notes, jobs, skipped, default_path))
    print(f"verdict: {verdict[0]}; report -> {args.report}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

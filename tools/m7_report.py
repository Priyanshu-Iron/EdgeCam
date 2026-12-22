"""Write the M7 report from the benchmark analysis (M7 spec 11.3).

m7_report.py --bench FILE --tuning FILE --notes FILE --report docs/reports/M7-report.md
"""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import m7_render  # noqa: E402


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--bench", required=True, type=Path)
    ap.add_argument("--tuning", type=Path)
    ap.add_argument("--notes", type=Path)
    ap.add_argument("--report", required=True, type=Path)
    args = ap.parse_args(argv)
    try:
        bench = json.loads(args.bench.read_text())
        if bench.get("schemaVersion") != 1:
            raise ValueError(f"{args.bench}: schemaVersion must be 1")
        tuning = json.loads(args.tuning.read_text()) if args.tuning else None
        text = m7_render.render(bench, tuning, args.notes.read_text() if args.notes else None)
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(text)
    except (OSError, ValueError) as e:
        print(e, file=sys.stderr)
        return 1
    print(f"success criterion {bench['success']['verdict']}; report -> {args.report}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

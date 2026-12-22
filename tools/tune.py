#!/usr/bin/env python3
"""Tune HDR and Night on the bursts of session T (M7 spec 9).

tune.py --cli PATH --calibration DIR --jobs DIR --bursts DIR --session-t DIR [--benchmark-sessions DIR...] --tuned FILE --json FILE
        --work DIR [--dry-run]

Writes every candidate's metrics to --json and the next version of the tuned file to --tuned. --dry-run shows the split and writes
nothing. Exit 0 ok, 1 bad data, 2 usage.
"""
import argparse
import json
import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import tuned_params, tuning


def _plan(bursts, problems) -> tuple[list[str], list[str]]:
    tune, held, short = tuning.split(bursts)
    for text in problems + short:
        print(f"warning: {text}", file=sys.stderr)
    for title, names in (("Tuning", tune), ("Held out", held)):
        print(f"{title}: " + ", ".join(f"{b['name']} ({b['mode']} {b['setup']})" for b in bursts if b["name"] in names))
    return tune, held


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    for name in ("--cli", "--calibration", "--jobs", "--bursts", "--session-t", "--tuned", "--json", "--work"):
        ap.add_argument(name, required=True, type=Path)
    ap.add_argument("--benchmark-sessions", nargs="*", type=Path, default=[])
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args(argv)
    try:
        old = tuned_params.load(args.tuned)
        bursts, problems = tuning.session_bursts(args.jobs, args.bursts, args.session_t)
        if not bursts:
            raise ValueError("\n".join(["no usable bursts in session T", *problems]))
        tuning.refuse_benchmark(bursts, args.benchmark_sessions)
        tune, held = _plan(bursts, problems)
        modes = [m for m in tuning.STAGES if any(b["mode"] == m for b in bursts)]
        defaults = {m: tuning.mode_defaults(bursts, m) for m in modes}
        for m in modes:
            print(f"{m}: {sum(math.prod(map(len, tuning.GRID[s].values())) for s in tuning.STAGES[m])} candidates")
        if args.dry_run:
            return 0
        if not args.cli.is_file():
            raise ValueError(f"no pipeline-cli at {args.cli}")
        measurer = tuning.Measurer(args.cli, args.calibration, args.bursts, args.work)
        params = {b["name"]: b["params"] for b in bursts}
        results = {}
        for m in modes:
            def measure(name, overlay, mode=m):
                return measurer.measure(name, tuned_params.overlay({"modes": {mode: tuned_params.nest(overlay)}}, mode, params[name]))
            names = {b["name"] for b in bursts if b["mode"] == m}
            results[m] = tuning.run_mode(m, defaults[m], [n for n in tune if n in names], [n for n in held if n in names], measure,
                                         lambda text: print(text, flush=True))
            print(f"{m}: {results[m]['heldOut']}; {results[m]['choice'] or 'defaults'}")
        doc = tuning.tuned_document(old, results, measurer.pipeline_version, args.bursts)
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps({"schemaVersion": 1, "tunedVersion": doc["version"], "defaults": defaults, "problems": problems,
                                         "modes": results}, indent=2, allow_nan=False) + "\n")
        tuned_params.write(args.tuned, doc)
        print(f"{args.tuned}: version {doc['version']}, SHA-256 {tuned_params.sha256(args.tuned)}")
        return 0
    except (ValueError, OSError, RuntimeError) as e:
        print(f"tune: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

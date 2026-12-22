"""The blind review of ghosting and keeper shots (M7 spec 7.9).

blind_review.py prepare --sessions DIR... --setups GHOST-PHOTO GHOST-NIGHT KEEPER --out DIR [--seed N]
    Writes anonymous pictures and review.csv into the new folder DIR/review, and DIR/key.json beside it. Do not open key.json before the review.
    In review.csv, `ghosts` is the number of ghost artefacts of a GHOST picture, `keep` is y or n for a KEEPER picture.
blind_review.py collect --csv FILE --key FILE --json FILE
"""
import argparse
import json
import secrets
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import blind  # noqa: E402


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="action", required=True)
    p = sub.add_parser("prepare")
    p.add_argument("--sessions", nargs="+", required=True, type=Path)
    p.add_argument("--setups", nargs="+", required=True)
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--seed", type=int)
    c = sub.add_parser("collect")
    c.add_argument("--csv", required=True, type=Path)
    c.add_argument("--key", required=True, type=Path)
    c.add_argument("--json", required=True, type=Path)
    args = ap.parse_args(argv)
    try:
        if args.action == "prepare":
            seed = args.seed if args.seed is not None else secrets.randbelow(2**31)
            folder = blind.prepare(args.sessions, args.setups, args.out / "review", seed)
            print(f"review -> {folder}")
        else:
            args.json.write_text(json.dumps(blind.collect(args.csv, args.key), indent=2) + "\n")
            print(f"answers -> {args.json}")
    except (OSError, ValueError) as e:
        print(e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

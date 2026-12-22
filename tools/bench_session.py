"""Run a benchmark session: who took which photo of which setup (M7 spec 10).

bench_session.py start --out DIR --session B1        remember the phone's time and build
bench_session.py identify --out DIR                  after one photo each in stock, GCam and EdgeCam, in that order
bench_session.py mark --out DIR --setup ID --lux X [--lux-dark Y] [--after]
                                                     photos from now on belong to this setup; --after records the light at its end
bench_session.py check --out DIR                     counts of the latest setup against the shot list; exit 3 when it is not complete
bench_session.py pull --out DIR                      copy the photos and thermal logs
bench_session.py contact-sheet --out DIR             contact_sheet.jpg in DIR, to confirm the assignment
Exit 0 ok, 1 error, 2 usage. Needs a phone on adb, except contact-sheet.
"""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import bench_session as bs  # noqa: E402


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("action", choices=("start", "identify", "mark", "check", "pull", "contact-sheet"))
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--session")
    ap.add_argument("--setup")
    ap.add_argument("--lux", type=float)
    ap.add_argument("--lux-dark", type=float)
    ap.add_argument("--after", action="store_true")
    args = ap.parse_args(argv)
    if args.action == "start" and not args.session:
        ap.error("start needs --session")
    if args.action == "mark" and (not args.setup or args.lux is None):
        ap.error("mark needs --setup and --lux")
    code = 0
    try:
        if args.action == "start":
            result = bs.start(args.out, args.session)
        elif args.action == "identify":
            doc = bs.identify(args.out)
            result = {"packages": doc["packages"], "versions": doc["versions"]}
        elif args.action == "mark":
            result = bs.mark(args.out, args.setup, args.lux, args.lux_dark, phase="after" if args.after else "before")
        elif args.action == "check":
            result = bs.check(args.out)
            code = 3 if result["missing"] or result["extra"] or result["refused"] else 0
        elif args.action == "pull":
            doc = bs.pull(args.out)
            result = {"images": len(doc["images"]), "thermal": doc["thermal"]}
        else:
            path = args.out / "contact_sheet.jpg"
            bs.contact_sheet(args.out, path)
            result = {"contactSheet": str(path)}
    except bs.SessionError as e:
        print(e, file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2))
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

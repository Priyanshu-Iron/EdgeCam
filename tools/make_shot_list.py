"""Write docs/M7-shot-list.md from tools/bench/shot_list.json.

make_shot_list.py [--check] [--out FILE]   --check writes nothing and exits 1 when the file differs from the rendering
"""
import argparse
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from edgecam_tools import shot_list  # noqa: E402


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--out", type=Path, default=HERE.parent / "docs" / "M7-shot-list.md")
    args = ap.parse_args(argv)
    text = shot_list.render_markdown(*shot_list.load())
    if args.check:
        if not args.out.is_file() or args.out.read_text() != text:
            print(f"{args.out} is out of date: run python tools/make_shot_list.py", file=sys.stderr)
            return 1
        return 0
    args.out.write_text(text)
    print(f"shot list -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

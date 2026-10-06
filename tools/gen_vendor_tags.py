"""Generate camera/src/main/assets/vendor_tags.json from a `dumpsys media.camera` capture.

Usage: python tools/gen_vendor_tags.py <dump> <out>
"""
import json
import re
import sys

LINE = re.compile(
    r"^\s*0x[0-9a-fA-F]+ \((?P<tag>[^)]+)\) with type \d+ \((?P<type>byte|int32|float|int64|double|rational)\)"
    r" defined in section (?P<section>\S+)\s*$"
)


def parse(text):
    """Return a sorted, de-duplicated list of {"name", "type"} from the vendor tags section."""
    entries = set()
    in_section = False
    for line in text.splitlines():
        if line.startswith("== "):
            in_section = line.startswith("== Vendor tags:")
            continue
        if not in_section:
            continue
        match = LINE.match(line)
        if match:
            entries.add((f"{match['section']}.{match['tag']}", match["type"]))
    return [{"name": name, "type": type_} for name, type_ in sorted(entries)]


def main(argv):
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    with open(argv[1], encoding="utf-8", errors="replace") as f:
        tags = parse(f.read())
    with open(argv[2], "w", encoding="utf-8", newline="\n") as f:
        f.write("[\n" + ",\n".join(json.dumps(t) for t in tags) + "\n]\n")
    print(f"wrote {len(tags)} vendor tags to {argv[2]}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

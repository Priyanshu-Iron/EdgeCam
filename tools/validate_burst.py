"""validate_burst.py <folder> [...]: one line per check; exit 1 on any failure."""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst  # noqa: E402

GAIN_MAP_MESSAGE = "gain map present: RAW already has shading applied, so editors would correct twice"


def validate(folder: Path) -> list:
    """Returns (ok, message) per check."""
    results = []
    try:
        manifest = burst.load_manifest(folder)
        results.append((True, "burst.json parses"))
    except Exception as e:  # noqa: BLE001
        return [(False, f"burst.json does not parse: {e}")]
    entries = [f for f in manifest.get("frames", []) if f.get("file")]
    width, height = manifest.get("width"), manifest.get("height")
    opened = 0
    for entry in entries:
        name = entry["file"]
        path = folder / name
        if not path.is_file():
            results.append((False, f"{name}: file missing"))
            continue
        try:
            array = burst.read_dng(path)
        except Exception as e:  # noqa: BLE001
            results.append((False, f"{name}: does not open: {e}"))
            continue
        opened += 1
        if array.shape == (height, width):
            results.append((True, f"{name}: opens, {width}x{height}"))
        else:
            results.append((False, f"{name}: size {array.shape[1]}x{array.shape[0]} but burst.json says {width}x{height}"))
        try:
            gain = burst.has_gain_map(path)
        except Exception as e:  # noqa: BLE001
            results.append((False, f"{name}: gain map check failed: {e}"))
            continue
        results.append((not gain, f"{name}: {GAIN_MAP_MESSAGE}" if gain else f"{name}: no gain map"))
    count = len(list(folder.glob("*.dng")))
    results.append((count == len(entries), f"DNG count {count}, entries with a file {len(entries)}"))
    return results


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if not argv:
        print("usage: validate_burst.py <folder> [...]")
        return 2
    failed = False
    for arg in argv:
        folder = Path(arg)
        print(folder)
        for ok, message in validate(folder):
            print(f"  {'ok  ' if ok else 'FAIL'} {message}")
            failed |= not ok
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

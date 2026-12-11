"""EXIF baseline of the stock camera photos (spec section 10): ISO and exposure per JPEG, compared with the review range."""
import sys
from pathlib import Path

from PIL import Image

REVIEW_ISO = (10000, 18000)
REVIEW_EXPOSURE_S = (1 / 25, 1 / 17)
EXIF_IFD = 0x8769
TAG_ISO = 0x8827
TAG_ISO_ALT = 0x8831  # ISOSpeed
TAG_EXPOSURE = 0x829A


def _iso(ifd):
    value = ifd.get(TAG_ISO) or ifd.get(TAG_ISO_ALT)
    if isinstance(value, (tuple, list)):
        value = value[0] if value else None
    return int(value) if value is not None else None


def read_exposures(folder: Path) -> list:
    rows = []
    for path in sorted(Path(folder).iterdir()):
        if not path.is_file() or path.name.startswith("."):
            continue
        try:
            with Image.open(path) as img:
                ifd = img.getexif().get_ifd(EXIF_IFD)
            exposure = ifd.get(TAG_EXPOSURE)
            if isinstance(exposure, tuple):
                exposure = exposure[0] / exposure[1] if exposure[1] else None
            rows.append({"file": path.name, "iso": _iso(ifd),
                         "exposure_s": float(exposure) if exposure is not None else None})
        except Exception as e:  # Pillow raises several types for unreadable files
            rows.append({"file": path.name, "error": f"{type(e).__name__}: {e}"})
    return rows


def compare_with_reviews(rows: list) -> dict:
    good = [r for r in rows if "error" not in r and r.get("iso") is not None and r.get("exposure_s") is not None]
    if not good:
        return {"iso_min": None, "iso_max": None, "exposure_min_s": None, "exposure_max_s": None,
                "within_review_range": False}
    isos = [r["iso"] for r in good]
    exposures = [r["exposure_s"] for r in good]
    eps = 1e-9
    inside = any(
        REVIEW_ISO[0] <= r["iso"] <= REVIEW_ISO[1]
        and REVIEW_EXPOSURE_S[0] - eps <= r["exposure_s"] <= REVIEW_EXPOSURE_S[1] + eps
        for r in good
    )
    return {"iso_min": min(isos), "iso_max": max(isos), "exposure_min_s": min(exposures),
            "exposure_max_s": max(exposures), "within_review_range": inside}


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print("usage: exif_baseline.py <stock photo folder>")
        return 2
    rows = read_exposures(Path(argv[0]))
    for r in rows:
        print(r)
    print(compare_with_reviews(rows))
    return 0


if __name__ == "__main__":
    sys.exit(main())

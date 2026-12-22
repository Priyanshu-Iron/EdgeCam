"""Star count, star width, sky noise and hot pixels of one astro image (M6 spec 9).

astro_metrics.py <dng|jpg|png> [--mode raw|finished] [--mask FILE] [--plate-scale ARCSEC] --out JSON
A DNG is measured as raw (stars on its quad-mean grey image, hot pixels on the Bayer data), other images as finished.
Black, white and CFA come from burst.json beside the DNG when it lists the file, else from the DNG's own tags.
--mask is an image, non-zero on the foreground. --plate-scale is arcseconds per pixel of the measured image, which for a DNG
is the half-size grey image. Exit 0 ok, 2 unreadable input.
"""
import argparse
import json
import sys
from pathlib import Path

import numpy as np
import tifffile
from PIL import Image

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from edgecam_tools import astro_metrics as am, burst, sfr  # noqa: E402

KEYS = ("star_count", "median_fwhm_px", "median_fwhm_arcsec", "sky_noise", "sky_noise_rel")
BLACK_TAG, WHITE_TAG, CFA_TAG = 50714, 50717, 33422


def _numbers(value) -> list[float]:
    flat = np.atleast_1d(np.asarray(value, dtype=np.float64)).ravel()
    return flat.tolist()


def dng_levels(path: Path) -> tuple[float, float | None, str]:
    """(black, white, CFA pattern)."""
    try:
        doc = burst.load_manifest(path.parent)
        entry = next(e for e in doc["frames"] if e.get("file") == path.name)
        black = entry.get("dynamicBlackLevel") or entry["blackLevel"]
        return float(np.mean(black)), entry.get("whiteLevel"), doc["cfa"]
    except (OSError, ValueError, KeyError, StopIteration):
        pass
    black, white, cfa = 0.0, None, "GBRG"
    with burst._quiet_tifffile(), tifffile.TiffFile(str(path)) as tif:
        for page in burst._pages(tif):
            if int(page.photometric) != burst.CFA_PHOTOMETRIC:
                continue
            if BLACK_TAG in page.tags:
                v = _numbers(page.tags[BLACK_TAG].value)
                if page.tags[BLACK_TAG].dtype in (5, 10):  # rationals come as numerator, denominator pairs
                    v = [n / d for n, d in zip(v[::2], v[1::2]) if d]
                black = float(np.mean(v))
            if WHITE_TAG in page.tags:
                white = _numbers(page.tags[WHITE_TAG].value)[0]
            if CFA_TAG in page.tags:
                cfa = "".join("RGB"[int(c)] for c in bytes(page.tags[CFA_TAG].value))
            break
    return black, white, cfa


def load_mask(path: Path, shape, quads: bool) -> np.ndarray:
    m = np.array(Image.open(path).convert("L")) > 0
    if quads and m.shape[0] // 2 == shape[0] and m.shape[1] // 2 == shape[1]:
        m = m[:2 * shape[0], :2 * shape[1]].reshape(shape[0], 2, shape[1], 2).any(axis=(1, 3))
    if m.shape != tuple(shape):
        raise ValueError(f"mask {path} is {m.shape[1]}x{m.shape[0]}, the image {shape[1]}x{shape[0]}")
    return m


def run(path: Path, mode: str, mask_path: Path | None, plate_scale: float | None) -> dict:
    if mode == "raw":
        raw = burst.read_dng(path)
        black, white, cfa = dng_levels(path)
        img, saturation = am.grey_from_bayer(raw, black), None if white is None else white - black
        hot = am.hot_pixels_raw(raw, black, cfa)
    else:
        rgb = sfr.srgb_to_linear(np.array(Image.open(path).convert("RGB")))
        img, saturation = sfr.luminance(rgb), 1.0
        hot = am.hot_pixels_finished(rgb, *am.background(img))
    mask = load_mask(mask_path, img.shape, mode == "raw") if mask_path else None
    result = am.measure(img, saturation, mask, plate_scale)
    return {**{k: result[k] for k in KEYS}, "hot_pixels": len(hot)}


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("file", type=Path)
    ap.add_argument("--mode", choices=("raw", "finished"))
    ap.add_argument("--mask", type=Path)
    ap.add_argument("--plate-scale", type=float)
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args(argv)
    mode = args.mode or ("raw" if args.file.suffix.lower() in (".dng", ".tif", ".tiff") else "finished")
    try:
        result = run(args.file, mode, args.mask, args.plate_scale)
    except (OSError, ValueError, tifffile.TiffFileError) as e:
        print(f"cannot read {args.file}: {e}", file=sys.stderr)
        return 2
    args.out.write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

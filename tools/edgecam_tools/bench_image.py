"""Loading a camera app's saved picture for the benchmark: upright pixels in a known colour space (M7 spec 6.1)."""
import struct
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import ExifTags, Image, ImageOps

from . import colour

SUMMARY_TAGS = ("ExposureTime", "ISOSpeedRatings", "FocalLength", "Model", "Software", "DateTimeOriginal")
EXIF_IFD = 0x8769


class UnsupportedImage(ValueError):
    pass


@dataclass
class BenchImage:
    path: Path
    rgb: np.ndarray  # float32, encoded values in [0, 1], upright
    space: str       # "srgb" or "display-p3"
    width: int
    height: int
    exif: dict       # tag name -> value


def icc_description(icc: bytes) -> str:
    """The profile's description: ICC v2 text description or the first record of a v4 multi-localised one."""
    try:
        for i in range(struct.unpack_from(">I", icc, 128)[0]):
            signature, offset, size = struct.unpack_from(">4sII", icc, 132 + 12 * i)
            if signature != b"desc":
                continue
            tag = icc[offset:offset + size]
            if tag[:4] == b"desc":
                n = struct.unpack_from(">I", tag, 8)[0]
                return tag[12:12 + n].split(b"\0")[0].decode("latin-1")
            if tag[:4] == b"mluc":
                n, start = struct.unpack_from(">II", tag, 20)
                return tag[start:start + n].decode("utf-16-be").rstrip("\0")
            break
    except (struct.error, UnicodeDecodeError):
        pass
    raise UnsupportedImage("the colour profile has no readable description")


def _space(icc: bytes | None) -> str:
    if not icc:
        return "srgb"
    description = icc_description(icc)
    if "sRGB" in description:
        return "srgb"
    if "Display P3" in description:
        return "display-p3"
    raise UnsupportedImage(f"unsupported colour profile {description!r}")


def _exif(img: Image.Image) -> dict:
    exif = img.getexif()
    tags = {**dict(exif), **dict(exif.get_ifd(EXIF_IFD))}
    return {ExifTags.TAGS[k]: v for k, v in tags.items() if k in ExifTags.TAGS}


def load(path: Path) -> BenchImage:
    path = Path(path)
    with open(path, "rb") as f:
        head = f.read(12)
    if head[4:8] == b"ftyp":
        raise UnsupportedImage(f"{path.name}: HEIF: set the app to JPEG")
    try:
        with Image.open(path) as img:
            space = _space(img.info.get("icc_profile"))
            exif = _exif(img)
            rgb = np.asarray(ImageOps.exif_transpose(img).convert("RGB"), dtype=np.float32) / np.float32(255)
    except UnsupportedImage as e:
        raise UnsupportedImage(f"{path.name}: {e}") from None
    except (OSError, SyntaxError) as e:  # Pillow raises SyntaxError for some broken files
        raise UnsupportedImage(f"{path.name}: cannot be decoded ({e})") from e
    return BenchImage(path, rgb, space, rgb.shape[1], rgb.shape[0], exif)


def linear_rgb(img: BenchImage) -> np.ndarray:
    """Linear values in the image's own primaries."""
    return colour.srgb_decode(img.rgb)


def luminance(img: BenchImage) -> np.ndarray:
    """Linear Y relative to the D65 white."""
    return linear_rgb(img) @ colour.RGB_TO_XYZ[img.space][1].astype(img.rgb.dtype)


def exif_summary(img: BenchImage) -> dict:
    out = {}
    for tag in SUMMARY_TAGS:
        if tag in img.exif:
            v = img.exif[tag]
            if isinstance(v, (tuple, list)):
                v = v[0] if v else None
            out[tag] = v if isinstance(v, (str, int, type(None))) else float(v)
    return out

import pathlib
import struct
import sys

import numpy as np
import pytest
from PIL import Image

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import bench_image


def make_icc(desc: str, v4: bool = False) -> bytes:
    """A profile with only a header and a description tag, enough to identify it."""
    if v4:
        text = desc.encode("utf-16-be")
        tag = b"mluc" + struct.pack(">4xII", 1, 12) + b"enUS" + struct.pack(">II", len(text), 28) + text
    else:
        text = desc.encode("ascii") + b"\0"
        tag = b"desc" + struct.pack(">4xI", len(text)) + text + bytes(78)
    head = bytearray(128)
    struct.pack_into(">I", head, 0, 128 + 4 + 12 + len(tag))
    head[8:12] = b"\x04\x30\0\0" if v4 else b"\x02\x10\0\0"
    head[12:24] = b"mntrRGB XYZ "
    head[36:40] = b"acsp"
    return bytes(head) + struct.pack(">I", 1) + b"desc" + struct.pack(">II", 144, len(tag)) + tag


def _save(path, rgb, **kw):
    Image.fromarray(rgb).save(path, **kw)
    return path


def test_orientation(tmp_path):
    rgb = np.zeros((20, 40, 3), np.uint8)
    rgb[:4, :4] = (255, 0, 0)
    exif = Image.Exif()
    exif[0x0112] = 6
    exif[0x0110] = "Fake Phone"
    exif.get_ifd(0x8769)[0x829A] = 0.01
    img = bench_image.load(_save(tmp_path / "a.jpg", rgb, quality=100, subsampling=0, exif=exif))
    assert (img.width, img.height) == (20, 40) and img.rgb.shape == (40, 20, 3) and img.rgb.dtype == np.float32
    assert img.rgb[:4, -4:, 0].mean() > 0.8 and img.rgb[:4, :4, 0].mean() < 0.2
    summary = bench_image.exif_summary(img)
    assert summary["Model"] == "Fake Phone" and summary["ExposureTime"] == pytest.approx(0.01) and "Software" not in summary


@pytest.mark.parametrize("icc, space", [(None, "srgb"), (make_icc("Display P3"), "display-p3"), (make_icc("sRGB IEC61966-2.1"), "srgb"),
                                        (make_icc("Display P3", v4=True), "display-p3")])
def test_profiles(tmp_path, icc, space):
    kw = {"icc_profile": icc} if icc else {}
    assert bench_image.load(_save(tmp_path / "a.jpg", np.zeros((8, 8, 3), np.uint8), **kw)).space == space


def test_unknown_profiles(tmp_path):
    path = _save(tmp_path / "a.jpg", np.zeros((8, 8, 3), np.uint8), icc_profile=make_icc("Adobe RGB (1998)"))
    with pytest.raises(bench_image.UnsupportedImage, match=r"Adobe RGB \(1998\)"):
        bench_image.load(path)
    path = _save(tmp_path / "b.jpg", np.zeros((8, 8, 3), np.uint8), icc_profile=b"garbage")
    with pytest.raises(bench_image.UnsupportedImage, match="profile"):
        bench_image.load(path)


def test_heif_refused(tmp_path):
    path = tmp_path / "a.jpg"
    path.write_bytes(b"\x00\x00\x00\x18ftypheic" + bytes(100))
    with pytest.raises(bench_image.UnsupportedImage, match="HEIF"):
        bench_image.load(path)
    path.write_bytes(b"not an image")
    with pytest.raises(bench_image.UnsupportedImage, match="a.jpg"):
        bench_image.load(path)


def test_luminance(tmp_path):
    img = bench_image.load(_save(tmp_path / "g.png", np.full((16, 16, 3), 118, np.uint8)))
    assert np.abs(bench_image.luminance(img) - 0.18116).max() < 1e-4
    green = np.zeros((16, 16, 3), np.uint8)
    green[..., 1] = 255
    img = bench_image.load(_save(tmp_path / "p.png", green, icc_profile=make_icc("Display P3")))
    assert img.space == "display-p3"
    assert np.abs(bench_image.luminance(img) - 0.6917).max() < 1e-4
    assert bench_image.linear_rgb(img)[0, 0] == pytest.approx([0, 1, 0], abs=1e-6)

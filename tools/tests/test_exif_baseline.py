import sys
from pathlib import Path

import pytest
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import exif_baseline  # noqa: E402


def make_jpeg(path: Path, iso: int, exposure: tuple):
    img = Image.new("RGB", (8, 8))
    exif = Image.Exif()
    ifd = exif.get_ifd(0x8769)
    ifd[0x8827] = iso
    ifd[0x829A] = exposure
    exif[0x8769] = ifd
    img.save(path, exif=exif)


@pytest.fixture
def folder(tmp_path):
    make_jpeg(tmp_path / "a.jpg", 12800, (1, 20))
    make_jpeg(tmp_path / "b.jpg", 400, (1, 100))
    return tmp_path


def test_read_exposures_returns_both(folder):
    rows = {r["file"]: r for r in exif_baseline.read_exposures(folder)}
    assert rows["a.jpg"]["iso"] == 12800
    assert rows["a.jpg"]["exposure_s"] == pytest.approx(0.05)
    assert rows["b.jpg"]["iso"] == 400


def test_compare_in_range(folder):
    c = exif_baseline.compare_with_reviews(exif_baseline.read_exposures(folder))
    assert c["iso_min"] == 400 and c["iso_max"] == 12800
    assert c["within_review_range"] is True


def test_compare_out_of_range(folder):
    (folder / "a.jpg").unlink()
    c = exif_baseline.compare_with_reviews(exif_baseline.read_exposures(folder))
    assert c["within_review_range"] is False


def test_non_jpeg_returned_with_error(tmp_path):
    (tmp_path / "x.jpg").write_text("not an image")
    rows = exif_baseline.read_exposures(tmp_path)
    assert len(rows) == 1 and "error" in rows[0]
    assert exif_baseline.compare_with_reviews(rows)["within_review_range"] is False

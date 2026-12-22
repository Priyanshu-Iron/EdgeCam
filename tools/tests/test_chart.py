import json
import pathlib
import re
import subprocess
import sys

import numpy as np
import pytest
from PIL import Image

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import chart
from edgecam_tools.resample import bilinear

PX_PER_MM = 300 / 25.4


def warp_chart(scale=0.35, degrees=2.0, t=(100, 60), shape=(1200, 1600), background=128.0, noise=2.0, seed=1):
    """The 300 dpi chart under x' = scale R x + t (pixel-centre coordinates); returns the image and the 2x3 mm -> px map."""
    img = chart.render_chart(300).astype(np.float64)
    c, s = np.cos(np.radians(degrees)), np.sin(np.radians(degrees))
    m = scale * np.array([[c, -s], [s, c]])
    inv = np.linalg.inv(m)
    y, x = np.indices(shape, dtype=np.float64)
    dx, dy = x - t[0], y - t[1]
    out = bilinear(img, inv[0, 0] * dx + inv[0, 1] * dy, inv[1, 0] * dx + inv[1, 1] * dy, background)
    out += np.random.default_rng(seed).normal(0, noise, shape)
    affine = np.column_stack([m * PX_PER_MM, np.asarray(t, dtype=float) + m @ [-0.5, -0.5]])
    return out, affine


def _map(affine, pts):
    return np.asarray(pts, dtype=float) @ affine[:, :2].T + affine[:, 2]


def test_render():
    img = chart.render_chart(300)
    assert img.dtype == np.uint8 and img.shape == (2480, 3508)

    def at(x, y):
        return img[round(y * PX_PER_MM), round(x * PX_PER_MM)]

    assert at(12, 12) == 0 and at(257, 40) == 130 and at(62, 62) == 100
    x0, x1, y0, y1 = (round(v * PX_PER_MM) for v in (132, 212, 65, 145))
    assert img[y0:y1, x0:x1].std() > 30


def test_find_fiducials_warped():
    img, affine = warp_chart()
    found = chart.find_fiducials(img)
    assert found is not None and len(found) == 4
    assert np.hypot(*(np.array(found) - _map(affine, chart.FIDUCIALS_MM)).T).max() < 1.5
    fit = chart.fit_affine(chart.FIDUCIALS_MM, found)
    corners = [(0, 0), (297, 0), (0, 210), (297, 210)]
    assert np.hypot(*(_map(fit, corners) - _map(affine, corners)).T).max() < 1.0


def test_find_fiducials_none():
    assert chart.find_fiducials(np.full((600, 800), 128.0)) is None


def test_map_rois_scale():
    identity = np.array([[1.0, 0, 0], [0, 1.0, 0]])
    assert chart.map_point(identity, (100, 100), 2, (2048, 1536)) == pytest.approx((-1847.5, -1335.5))
    mm = chart.chart_rois_mm()
    px = chart.map_rois(identity, scale=2, offset=(2048, 1536))
    assert [len(mm[k]) for k in ("edgesV", "edgesH", "flat")] == [4, 4, 2]
    cx, cy, w, h = mm["deadLeaves"]
    x0, y0, x1, y1 = px["deadLeaves"]
    assert ((x0 + x1) / 2, (y0 + y1) / 2) == pytest.approx((2 * cx + 0.5 - 2048, 2 * cy + 0.5 - 1536))
    assert (x1 - x0, y1 - y0) == pytest.approx((2 * w, 2 * h))


def test_edge_rois_hold_one_edge():
    """Every edge region is centred on the grey step between the square (100) and its surround (200)."""
    img = chart.render_chart(300)
    for key, axis in (("edgesV", 1), ("edgesH", 0)):
        for cx, cy, w, h in chart.chart_rois_mm()[key]:
            assert (w, h) == ((16.0, 30.0) if key == "edgesV" else (30.0, 16.0))
            x0, x1, y0, y1 = (round(v * PX_PER_MM) for v in (cx - w / 2, cx + w / 2, cy - h / 2, cy + h / 2))
            roi = img[y0:y1, x0:x1]
            assert roi.min() == 100 and roi.max() == 200
            assert roi.mean() == pytest.approx(150, abs=1.5)
            ends = np.take(roi, [0, -1], axis=axis)
            assert set(np.unique(ends)) == {100, 200}


def test_make_sr_chart(tmp_path):
    r = subprocess.run([sys.executable, str(TOOLS / "make_sr_chart.py"), "--out", str(tmp_path)], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    with Image.open(tmp_path / "chart.png") as im:
        assert im.size == (3508, 2480) and im.info["dpi"] == pytest.approx((300, 300), abs=0.1)
    # Pillow writes PDF but cannot open it, so the page box and the embedded image are read from the file itself.
    pdf = (tmp_path / "chart.pdf").read_bytes()
    assert re.search(rb"/Width 3508\b", pdf) and re.search(rb"/Height 2480\b", pdf)
    box = [float(v) for v in re.search(rb"/MediaBox \[([^\]]*)\]", pdf).group(1).split()]
    assert 3508 * 72 / (box[2] - box[0]) == pytest.approx(300, abs=0.01)
    assert 2480 * 72 / (box[3] - box[1]) == pytest.approx(300, abs=0.01)
    doc = json.loads((tmp_path / "chart_layout.json").read_text())
    assert [tuple(p) for p in doc["fiducialsMm"]] == chart.FIDUCIALS_MM
    assert doc["beta"] == pytest.approx(chart.chart_beta()) and 1.5 < doc["beta"] < 3.5

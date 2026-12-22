import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from edgecam_tools import bench_charts, bench_register as reg, chart
from edgecam_tools.acutance import render_dead_leaves
from edgecam_tools.resample import bilinear
from test_chart import warp_chart

S = 300 / 25.4


def _corners(rois):
    return np.array([(cx + i * w / 2, cy + j * h / 2) for cx, cy, w, h in rois for i in (-1, 1) for j in (-1, 1)])


def _chart_corners():
    r = chart.chart_rois_mm()
    return _corners(r["edgesV"] + r["edgesH"] + r["flat"] + [r["deadLeaves"]])


def _affine(affine, pts):
    return np.asarray(pts, dtype=float) @ affine[:, :2].T + affine[:, 2]


def _rot90_points(p, k, shape):
    """Where np.rot90(image, k) puts the pixel positions p of an image of `shape`."""
    h, w = shape
    for _ in range(k):
        p = np.column_stack([p[:, 1], w - 1 - p[:, 0]])
        h, w = w, h
    return p


@pytest.fixture(scope="module")
def warped():
    return warp_chart()


@pytest.mark.parametrize("k", range(4))
def test_chart_rotations(warped, k):
    img, affine = warped
    fit = reg.locate_chart(np.rot90(img, k))
    assert fit is not None and fit.rotation == 90 * k
    truth = _rot90_points(_affine(affine, _chart_corners()), k, img.shape)
    assert np.hypot(*(reg.map_mm(fit, _chart_corners()) - truth).T).max() < 1.5
    assert fit.px_per_mm == pytest.approx(0.35 * S, rel=0.005) and fit.residual_px < 0.5


def test_chart_downsampled(warped):
    """An image over 2000 px goes through the box downsampling and back to full-resolution coordinates."""
    img, affine = warped
    big = np.kron(img, np.ones((2, 2)))
    small, f = reg.downsample_box(big, 2000)
    assert f == 2 and np.allclose(small, img)
    fit = reg.locate_chart(big)
    truth = 2 * _affine(affine, _chart_corners()) + 0.5
    assert np.hypot(*(reg.map_mm(fit, _chart_corners()) - truth).T).max() < 2.0


def test_manual_fiducials(warped):
    img, affine = warped
    fit = reg.locate_chart(np.rot90(img), _rot90_points(_affine(affine, chart.FIDUCIALS_MM), 1, img.shape)[[1, 3, 0, 2]])
    assert fit.rotation == 90 and fit.residual_px < 1e-6
    assert reg.locate_chart(np.full(img.shape, 128.0), _affine(affine, chart.FIDUCIALS_MM)) is None


def test_chart_orientation_rejected(warped):
    img, affine = warped
    inv = np.linalg.inv(affine[:, :2])
    y, x = np.indices(img.shape)
    mm = (np.stack([x, y], axis=-1) - affine[:, 2]) @ inv.T
    img = img.copy()
    for cx, cy in chart.SQUARES_MM:
        img[np.abs(mm - [cx, cy]).max(axis=-1) < 38] = 200
    assert chart.find_fiducials(img) is not None and reg.locate_chart(img) is None


def test_scale_along():
    fit = reg.ChartFit(np.array([[4.0, 0, 0], [0, 2.0, 0]]), 8**0.5, 0.0, 0)
    assert reg.scale_along(fit, (1, 0)) == 4.0 and reg.scale_along(fit, (0, 1)) == 2.0


def wedge_scene(scale=0.2, angles=(1.0, -1.5), shape=(900, 1800), centres=((450, 450), (1350, 450)), sheets=None, background=100.0):
    """Two wedge sheets side by side; returns the image and each sheet's 2x3 mm -> px map."""
    sheets = sheets or [bench_charts.render_wedge_sheet(300).astype(float)] * 2
    out, affines = np.full(shape, background), []
    y, x = np.indices(shape, dtype=float)
    for sheet, angle, (cx, cy) in zip(sheets, angles, centres):
        c, s = np.cos(np.radians(angle)), np.sin(np.radians(angle))
        m = scale * np.array([[c, -s], [s, c]])
        t = np.array([cx, cy]) - m @ [1753.5, 1239.5]
        inv = np.linalg.inv(m)
        u, v = inv[0, 0] * (x - t[0]) + inv[0, 1] * (y - t[1]), inv[1, 0] * (x - t[0]) + inv[1, 1] * (y - t[1])
        warped = bilinear(sheet, u, v, np.nan)
        out = np.where(np.isnan(warped), out, warped)
        affines.append(np.column_stack([m * S, t + m @ [-0.5, -0.5]]))
    return out, affines


def test_wedge_sheets():
    img, affines = wedge_scene()
    found = reg.locate_wedge_sheets(img)
    assert found is not None
    centres = np.array([r[:2] for r in bench_charts.wedge_step_rois_mm()])
    for fit, affine in zip(found, affines):
        assert fit.rotation == 0
        assert np.hypot(*(reg.map_mm(fit, centres) - _affine(affine, centres)).T).max() < 1.5
    left, right = (reg.map_mm(f, centres)[:, 0].max() for f in found)
    assert left < 900 < right
    turned = reg.locate_wedge_sheets(img[::-1, ::-1])
    assert [f.rotation for f in turned] == [180, 180]
    assert reg.locate_wedge_sheets(np.full((900, 1800), 100.0)) is None


@pytest.fixture(scope="module")
def similar():
    rng = np.random.default_rng(4)
    y, x = np.indices((900, 1200), dtype=float)
    scene = np.zeros((900, 1200))
    for _ in range(60):
        fx, fy = rng.uniform(-0.1, 0.1, 2)
        scene += np.cos(2 * np.pi * (fx * x + fy * y) + rng.uniform(0, 2 * np.pi))
    scene = 0.4 + 0.02 * scene
    scene[200:712, 300:812] = render_dead_leaves(512, 2, 60, seed=4)
    v, u = np.indices((820, 1100), dtype=float)
    return np.clip(scene, 0, 1), np.clip(bilinear(scene, (u - 13.4) / 1.07, (v + 7.2) / 1.07, 0.4), 0, 1)


@pytest.mark.parametrize("rotated", [False, True])
def test_fit_similar(similar, rotated):
    ref, img = similar
    fit = reg.fit_similar(ref, img[::-1, ::-1] if rotated else img)
    assert fit is not None and fit.rotated180 is rotated and fit.peak >= 0.05
    assert fit.scale == pytest.approx(1.07, rel=0.002)
    assert (fit.tx, fit.ty) == pytest.approx((13.4, -7.2), abs=0.5)


def test_fit_similar_other_size(similar):
    """An app that saves twice the pixels: the scale is relative to the full-resolution files."""
    ref, img = similar
    fit = reg.fit_similar(ref, np.kron(img, np.ones((2, 2))))
    assert fit.scale == pytest.approx(2.14, rel=0.002) and (fit.tx, fit.ty) == pytest.approx((27.3, -13.9), abs=1.5)


def test_fit_similar_unrelated(similar):
    assert reg.fit_similar(similar[0], np.random.default_rng(9).random((820, 1100))) is None


def test_common_region():
    def fit(scale, tx, ty):
        return reg.SimilarFit(scale, tx, ty, False, 1.0)

    same = ((3000, 4000), fit(1, 0, 0))
    assert reg.common_region((3000, 4000), [same]) == (80, 60, 3920, 2940)
    assert reg.common_region((3000, 4000), [same, ((1500, 2000), fit(0.5, 0, 0))]) == (80, 60, 3920, 2940)
    # image px = ref px + t: an image whose view starts 100 px into the reference has tx = -100.
    assert reg.common_region((3000, 4000), [((3000, 4000), fit(1, -100, 0))])[0] == 100 + 78
    assert reg.common_region((3000, 4000), [((3000, 4000), fit(1, 100, 0))])[::2] == (78, 3900 - 78)
    with pytest.raises(ValueError, match="overlap"):
        reg.common_region((3000, 4000), [((3000, 4000), fit(1, 5000, 0))])

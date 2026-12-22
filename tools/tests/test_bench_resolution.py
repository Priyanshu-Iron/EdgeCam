import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import bench_resolution as br, chart
from edgecam_tools.bench_register import ChartFit
from edgecam_tools.resample import bilinear
from edgecam_tools.sfr import edge_mtf, mtf50, render_slanted_edge, srgb_to_linear


def truth_px(sigma):
    """MTF50 in cycles per px of a Gaussian edge seen through the pixel aperture."""
    lo, hi = 0.01, 0.99
    for _ in range(60):
        f = (lo + hi) / 2
        lo, hi = (f, hi) if np.exp(-2 * np.pi**2 * sigma**2 * f**2) * abs(np.sinc(f)) > 0.5 else (lo, f)
    return (lo + hi) / 2


def edge_image(sx, sy, sigma, fail=()):
    """An image with a slanted edge at each of the chart's 8 edge regions, and its fit."""
    y = np.full((round(210 * sy), round(297 * sx)), 0.5)
    rois = chart.chart_rois_mm()
    for i, (cx, cy, w, h) in enumerate(rois["edgesV"] + rois["edgesH"]):
        if i in fail:
            continue
        pw, ph = round((w + 2) * sx), round((h + 2) * sy)
        edge = render_slanted_edge(pw, ph, 5, sigma, 0.2, 0.8) if i < 4 else render_slanted_edge(ph, pw, 5, sigma, 0.2, 0.8).T
        x0, y0 = round(cx * sx - pw / 2), round(cy * sy - ph / 2)
        y[y0:y0 + ph, x0:x0 + pw] = edge
    return y, ChartFit(np.array([[sx, 0, 0], [0, sy, 0.0]]), (sx * sy) ** 0.5, 0.0, 0)


def test_edge_normals():
    n = np.array(br.edge_normals_mm())
    assert n.shape == (8, 2) and np.allclose(np.hypot(*n.T), 1)
    a = np.radians(5)
    assert np.allclose(np.abs(n[:4]), [np.cos(a), np.sin(a)]) and np.allclose(np.abs(n[4:]), [np.sin(a), np.cos(a)])


@pytest.mark.parametrize("scale, sigma", [(4.0, 1.0), (2.0, 0.5)])
def test_mtf50_object_space(scale, sigma):
    y, fit = edge_image(scale, scale, sigma)
    rows = br.edge_results(y, fit)
    assert len(rows) == 8 and all(r["error"] is None for r in rows)
    want = truth_px(sigma) * scale
    for r in rows:
        assert r["mtf50Mm"] == pytest.approx(want, rel=0.03)
    if scale == 4.0:
        assert want == pytest.approx(0.720, abs=0.001)
        res = br.chart_resolution(y, fit, None)
        assert res["mtf50Mm"] == pytest.approx(0.720, rel=0.03) and res["acutance"] is None and res["pxPerMm"] == 4.0
        assert res["lwph"] == pytest.approx(truth_px(1.0) * 2 * y.shape[0], rel=0.03)
        assert abs(res["overshootMax"]) < 0.02


def test_anisotropic_scale():
    y, fit = edge_image(4.0, 3.0, 1.0)
    rows = br.edge_results(y, fit)
    for r in rows[:4]:
        assert r["mtf50Mm"] / r["mtf50Px"] == pytest.approx(4, rel=0.01)
    for r in rows[4:]:
        assert r["mtf50Mm"] / r["mtf50Px"] == pytest.approx(3, rel=0.01)


def test_missing_edges():
    y, fit = edge_image(4.0, 4.0, 1.0, fail=(0, 5))
    res = br.chart_resolution(y, fit, None)
    assert [e["error"] is None for e in res["edges"]] == [False, True, True, True, True, False, True, True]
    assert res["mtf50Mm"] == pytest.approx(0.720, rel=0.03)
    res = br.chart_resolution(np.full_like(y, 0.5), fit, None)
    assert res["mtf50Mm"] is None and res["lwph"] is None


@pytest.fixture(scope="module")
def blurred_chart():
    """The chart's dead leaves and flats in linear light with an object-space Gaussian blur of 0.5 mm, at 300 dpi."""
    img = srgb_to_linear(chart.render_chart(300))
    fy, fx = np.fft.fftfreq(img.shape[0])[:, None], np.fft.rfftfreq(img.shape[1])[None, :]
    sigma = 0.5 * 300 / 25.4
    return np.fft.irfft2(np.fft.rfft2(img) * np.exp(-2 * np.pi**2 * sigma**2 * (fx**2 + fy**2)), s=img.shape)


def _at(blurred, scale, noise=0.0):
    x, y = np.meshgrid((np.arange(round(297 * scale)) + 0.5) / scale, (np.arange(round(210 * scale)) + 0.5) / scale)
    s = 300 / 25.4
    img = bilinear(blurred, x * s - 0.5, y * s - 0.5)
    if noise:
        img = img + np.random.default_rng(1).normal(0, noise, img.shape)
    return img, ChartFit(np.array([[scale, 0, -0.5], [0, scale, -0.5]]), scale, 0.0, 0)


def test_acutance_common_magnification(blurred_chart):
    a, b = (br.acutance_common(*_at(blurred_chart, s), 3.0) for s in (2.0, 4.0))
    assert 0.3 < a < 1.0 and abs(a - b) < 0.03
    y, fit = _at(blurred_chart, 4.0)
    assert br.chart_resolution(y, fit, 3.0)["acutance"] == b


def test_noise_does_not_raise_acutance(blurred_chart):
    """A win needs 0.02, so a noisy camera must not gain a fair part of that. Mean of 8 shots at sigma 0.02."""
    y, fit = _at(blurred_chart, 4.0)
    clean = br.acutance_common(y, fit, 3.0)
    noisy = [br.acutance_common(y + np.random.default_rng(k).normal(0, 0.02, y.shape), fit, 3.0) for k in range(8)]
    assert np.mean(noisy) == pytest.approx(clean, abs=0.008)


def test_overshoot():
    ramp = np.concatenate([np.full(40, 0.2), np.linspace(0.2, 0.8, 21), np.full(40, 0.8)])
    assert br.overshoot(ramp) == pytest.approx(0, abs=1e-9)
    bump = ramp.copy()
    bump[62] = 0.86
    assert br.overshoot(bump) == pytest.approx(0.10, abs=1e-6)
    assert br.overshoot(bump[::-1]) == pytest.approx(0.10, abs=1e-6)


def test_keeper_rule():
    def shot(sigma):
        r = edge_mtf(render_slanted_edge(128, 128, 5, sigma, 0.2, 0.8))
        return 4 * mtf50(r["freq"], r["mtf"])

    tripod = float(np.median([shot(0.8) for _ in range(3)]))
    shots = [shot(s) for s in (0.8, 0.9, 1.1, 1.3)]
    assert np.abs(np.array(shots) / tripod - [1.00, 0.90, 0.75, 0.64]).max() < 0.02
    assert [br.keeper(m, tripod)[0] for m in shots] == [True, True, False, False]
    assert br.keeper(shots[0], tripod) == (True, "")
    assert br.keeper(0.71, 1.0) == (False, "MTF50 0.71 of tripod")
    assert br.keeper(None, 0.5) == (False, "chart not found")

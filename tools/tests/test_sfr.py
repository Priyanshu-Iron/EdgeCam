import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.sfr import EdgeError, edge_mtf, luminance, mtf50, render_slanted_edge, srgb_to_linear


def _root(sigma):
    def g(f):
        return np.exp(-2 * np.pi**2 * sigma**2 * f**2) * abs(np.sinc(f)) - 0.5
    lo, hi = 0.01, 0.9
    for _ in range(80):
        mid = (lo + hi) / 2
        if g(mid) > 0:
            lo = mid
        else:
            hi = mid
    return (lo + hi) / 2


def _m50(img):
    r = edge_mtf(img)
    return mtf50(r["freq"], r["mtf"]), r


@pytest.mark.parametrize("sigma", [0.6, 1.0])
def test_gaussian_edges(sigma):
    m, r = _m50(render_slanted_edge(128, 128, 5, sigma, 0.2, 0.8))
    assert m == pytest.approx(_root(sigma), rel=0.03)
    assert abs(r["angle_deg"] - 5) < 0.2


def test_transposed_edge():
    img = render_slanted_edge(128, 128, 5, 0.8, 0.2, 0.8)
    a, ra = _m50(img)
    b, rb = _m50(img.T.copy())
    assert b == pytest.approx(a, rel=0.01)
    assert rb["transposed"] is True and ra["transposed"] is False


def test_noise_tolerant():
    img = render_slanted_edge(128, 128, 5, 0.8, 0.2, 0.8)
    a, _ = _m50(img)
    noisy = img + np.random.default_rng(3).normal(0, 0.005, img.shape)
    b, _ = _m50(noisy)
    assert b == pytest.approx(a, rel=0.05)


def test_angle_limits():
    with pytest.raises(EdgeError, match="edge angle"):
        edge_mtf(render_slanted_edge(128, 128, 0.5, 0.8, 0.2, 0.8))


def test_mtf50_none():
    f = np.linspace(0, 1, 11)
    assert mtf50(f, np.full(11, 0.9)) is None
    assert mtf50(np.array([0.1, 0.2]), np.array([0.8, 0.4])) == pytest.approx(0.175)


def test_luminance_and_srgb():
    rgb = np.zeros((1, 1, 3))
    rgb[0, 0] = [1, 0, 0]
    assert luminance(rgb)[0, 0] == pytest.approx(0.2126)
    lin = srgb_to_linear(np.array([0, 255, 128], dtype=np.uint8))
    assert lin[0] == 0 and lin[1] == pytest.approx(1.0) and lin[2] == pytest.approx(0.2158, abs=1e-3)

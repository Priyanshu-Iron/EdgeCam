import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import noise_fit as nf
from edgecam_tools import stats

WHITE = 1023.0


def _vignette_frames(rng, offsets=(0.0, 0.0, 0.0, 0.0)):
    h, w = 192, 256
    xx = np.linspace(0, 1, w)[None, :] * np.ones((h, 1))
    mean = 20 + 580 * xx
    frames = [mean + o + rng.normal(size=(h, w)) * np.sqrt(0.8 * mean + 4) for o in offsets]
    return np.stack(frames)


def _fit(frames, rng):
    blacks = np.zeros(len(frames))
    s, v = nf.block_stats(frames, blacks, WHITE, block=16)
    dark = rng.normal(size=(4, 192, 256)) * 2.0
    ds, dv = nf.block_stats(dark, np.zeros(4), WHITE, block=16)
    pts = nf.bin_points(np.concatenate([s, ds]), np.concatenate([v, dv]), WHITE)
    return nf.fit_linear(pts)


def test_fit_recovers_known_model():
    rng = np.random.default_rng(1)
    a, b, rms = _fit(_vignette_frames(rng), rng)
    assert a == pytest.approx(0.8, rel=0.03)
    assert b == pytest.approx(4.0, rel=0.03)
    assert nf.fit_quality(rms) == "good"


def test_frame_brightness_flicker_is_removed():
    rng = np.random.default_rng(1)
    # (1.00, 1.03, 0.98, 1.01) x the ~300 DN mean level, as whole-frame offsets: spec 6.6 removes
    # each frame's mean deviation (additive), not a per-pixel gain.
    a, _, _ = _fit(_vignette_frames(rng, (0.0, 9.0, -6.0, 3.0)), rng)
    assert a == pytest.approx(0.8, rel=0.05)


def test_clipped_and_hot_blocks_are_dropped():
    frames = np.full((4, 32, 96), 100.0)
    frames[:, :32, 0:32] = 1023.0
    frames[:, 5, 40] = 900.0
    s, v = nf.block_stats(frames, np.zeros(4), WHITE, block=32)
    assert len(s) == 1 and len(v) == 1
    assert s[0] == pytest.approx(100.0)


def test_negative_intercept_is_clamped():
    pts = [nf.Bin(float(s), 2.0 * s - 5.0, 10) for s in np.linspace(10, 100, 10)]
    a, b, _ = nf.fit_linear(pts)
    assert b == 0.0 and a > 0.0


def test_too_few_points_is_none():
    assert nf.fit_linear([nf.Bin(10, 5, 9), nf.Bin(20, 9, 9)]) is None


def test_all_zero_variance_is_none():
    assert nf.fit_linear([nf.Bin(s, 0.0, 9) for s in (1.0, 5.0, 9.0, 20.0)]) is None


def test_fit_quality_thresholds():
    assert nf.fit_quality(0.10) == "good"
    assert nf.fit_quality(0.20) == "fair"
    assert nf.fit_quality(0.21) == "poor"


def test_white_noise_shape_is_flat():
    rng = np.random.default_rng(2)
    noise = nf.temporal_noise(rng.normal(size=(16, 256, 256)))
    assert noise.shape == (15, 256, 256)
    shape, sigma2 = nf.noise_shape(noise)
    assert len(shape) == 8
    assert sigma2 == pytest.approx(1.0, abs=0.1)
    # spec 6.5 removes each tile's mean before windowing, which takes ~19% off bin 0 (5 frequencies)
    assert abs(shape[0] - 1) < 0.25
    assert all(abs(x - 1) < 0.1 for x in shape[1:])
    assert abs(nf.correlation_factor(noise) - 1) < 0.05


def test_correlated_noise():
    rng = np.random.default_rng(3)
    white = rng.normal(size=(16, 256, 256))
    f = np.zeros_like(white)
    f[..., 1:-1] = (white[..., :-2] + 2 * white[..., 1:-1] + white[..., 2:]) / 4
    noise = nf.temporal_noise(f[..., 1:-1])
    assert abs(nf.correlation_factor(noise) - 1.667) < 0.05
    shape, _ = nf.noise_shape(noise)
    assert shape[0] > shape[7]
    counts = np.bincount(nf.radial_bins().ravel(), minlength=8)
    assert abs(np.dot(shape, counts) / 256 - 1) < 0.02


def test_radial_bins():
    r = nf.radial_bins()
    assert r[0, 0] == 0
    assert r[8, 8] == 7
    assert np.bincount(r.ravel(), minlength=8).sum() == 256


def test_raised_cosine():
    w = nf.raised_cosine()
    assert w.shape == (16,)
    assert w[0] == pytest.approx(0.5 - 0.5 * np.cos(2 * np.pi * 0.5 / 16))


def test_dark_stats_excludes_hot_pixels():
    rng = np.random.default_rng(4)
    planes = 64 + rng.normal(size=(4, 64, 64)) * 2.0
    planes[:, 10, 10] = 400.0
    var, off = nf.dark_stats(planes, np.full(4, 64.0))
    assert var == pytest.approx(4.0, rel=0.15)
    assert abs(off) < 0.2


def test_hal_prediction_matches_stats():
    assert nf.hal_predicted_variance([1e-4, 1e-6] * 4, 0, 479.5, 959.0) == \
        stats.predicted_variance_dn(1e-4, 1e-6, 479.5, 959.0)

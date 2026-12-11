import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import stats  # noqa: E402


def plane(w, h, f):
    return np.array([f(i) for i in range(w * h)], dtype=np.int64).reshape(h, w)


def test_temporal_variance_averages_per_pixel_variance():
    planes = [np.array([[v, 10]], dtype=np.int64) for v in (0, 2, 4)]
    assert stats.temporal_variance(planes) == pytest.approx(2.0, abs=1e-9)


def test_temporal_variance_needs_two_planes():
    with pytest.raises(ValueError):
        stats.temporal_variance([np.zeros((1, 1), dtype=np.int64)])


def test_temporal_variance_detrended_ignores_per_frame_offsets():
    noise = [[3, 7, 1, 9], [5, 2, 8, 4], [6, 6, 0, 3]]
    offsets = [0, 25, -12]
    original = [np.array(n, dtype=np.int64).reshape(2, 2) + 100 for n in noise]
    shifted = [o + off for o, off in zip(original, offsets)]
    expected = stats.temporal_variance_detrended(original)
    assert expected > 0
    assert stats.temporal_variance_detrended(shifted) == pytest.approx(expected, abs=1e-9)
    assert stats.temporal_variance(shifted) > expected + 50


def test_temporal_variance_detrended_offset_only_frames_have_zero_variance():
    planes = [np.array([[50 + o, 70 + o]], dtype=np.int64) for o in (0, 10, 20)]
    assert stats.temporal_variance_detrended(planes) == pytest.approx(0.0, abs=1e-9)


def test_neighbour_correlation_detects_sign_and_degenerate_input():
    zero = plane(8, 8, lambda i: 0)
    assert stats.neighbour_correlation(plane(8, 8, lambda i: 1 if i % 2 == 0 else -1), zero, 1, 0) == pytest.approx(-1.0, abs=1e-9)
    assert stats.neighbour_correlation(plane(8, 8, lambda i: i // 8), zero, 1, 0) == pytest.approx(1.0, abs=1e-9)
    assert np.isnan(stats.neighbour_correlation(plane(8, 8, lambda i: 7), zero, 1, 0))


def test_empty_bin_share_counts_gaps():
    assert stats.empty_bin_share([plane(100, 10, lambda i: 100 + 2 * (i % 6))]) == pytest.approx(5 / 11, abs=1e-9)
    assert stats.empty_bin_share([plane(100, 10, lambda i: 100 + i % 6)]) == pytest.approx(0.0, abs=1e-9)


def test_robust_sigma_uses_mad():
    assert stats.robust_sigma(np.array([1, 2, 3, 4, 100])) == pytest.approx(1.4826, abs=1e-9)


def test_hot_pixel_count_needs_persistence():
    persistent = {5, 500, 5000}
    frames = [plane(100, 100, lambda i, n=n: 200 if (i in persistent or (n == 0 and i == 42)) else 63 + i % 3) for n in range(3)]
    assert stats.hot_pixel_count(frames) == 3
    assert stats.hot_pixel_count([plane(100, 100, lambda i: 64) for _ in range(3)]) == 0


def test_predicted_variance_dn_scales_noise_profile():
    assert stats.predicted_variance_dn(1e-4, 1e-6, 479.5, 959.0) == pytest.approx(46.9037, abs=1e-3)

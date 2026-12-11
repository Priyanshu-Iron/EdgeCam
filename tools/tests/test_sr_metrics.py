import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import tifffile

from edgecam_tools.sr_metrics import flat_noise, grating_amplitude, grating_ratio, read_linear_rgb


def _grating():
    x = np.arange(256)
    return np.tile(10 * np.sin(2 * np.pi * 0.3 * x), (64, 1))


def test_grating():
    g = _grating()
    roi = (0, 0, 256, 64)
    assert grating_amplitude(g, roi, 0.3) == pytest.approx(10, rel=0.02)
    assert grating_amplitude(g, roi, 0.2) < 0.5
    assert grating_ratio(g, roi, 0.3, 0.2) > 0.95


def test_flat_noise():
    y = np.random.default_rng(4).normal(0, 2, (512, 512))
    roi = (0, 0, 512, 512)
    assert flat_noise(y, roi, False) == pytest.approx(2, rel=0.03)
    assert flat_noise(y, roi, True) == pytest.approx(1.0, rel=0.05)


def test_read_linear_rgb(tmp_path):
    a = np.zeros((4, 5, 3), dtype=np.uint16)
    a[0, 0] = 65535
    p = tmp_path / "l.tif"
    tifffile.imwrite(p, a)
    out = read_linear_rgb(p)
    assert out.shape == (4, 5, 3) and out[0, 0, 0] == 1.0 and out[1, 1, 1] == 0.0

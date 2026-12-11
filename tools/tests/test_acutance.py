import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.acutance import PPD_100, acutance, csf, fit_beta, ppd_print, radial_psd, render_dead_leaves, texture_mtf


@pytest.fixture(scope="module")
def dl():
    return render_dead_leaves(1024, 1, 100)


def _blur(img, sigma):
    f = np.fft.fftfreq(img.shape[0])
    g = np.exp(-2 * np.pi**2 * sigma**2 * (f[:, None] ** 2 + f[None, :] ** 2))
    return np.real(np.fft.ifft2(np.fft.fft2(img) * g))


def test_csf_and_conditions():
    assert csf(np.array(4.0)) == pytest.approx(3.0002, abs=1e-3)
    assert PPD_100 == pytest.approx(41.23, abs=0.01)
    assert ppd_print(3056) == pytest.approx(108.86, abs=0.01)


def test_unblurred_dead_leaves(dl):
    beta = fit_beta(dl)
    assert 1.5 < beta < 3.5
    freq, mtf = texture_mtf(dl, np.full_like(dl, 0.4), beta)
    sel = (freq >= 0.05) & (freq <= 0.4)
    assert 0.9 <= mtf[sel].mean() <= 1.1


def test_blurred_dead_leaves(dl):
    beta = fit_beta(dl)
    b = _blur(dl, 1.0)
    freq, mtf = texture_mtf(b, np.full_like(b, 0.4), beta)
    for f0, want in ((0.1, 0.821), (0.2, 0.454)):
        assert abs(mtf[np.argmin(abs(freq - f0))] - want) < 0.08
    assert acutance(freq, mtf, PPD_100) == pytest.approx(acutance(freq, np.exp(-2 * np.pi**2 * freq**2), PPD_100), abs=0.03)


def test_noise_subtraction(dl):
    beta = fit_beta(dl)
    img = dl + np.random.default_rng(1).normal(0, 0.02, dl.shape)
    flat = 0.4 + np.random.default_rng(2).normal(0, 0.02, dl.shape)
    freq, mtf = texture_mtf(img, flat, beta)
    sel = (freq >= 0.05) & (freq <= 0.3)
    assert 0.85 <= mtf[sel].mean() <= 1.15


def test_acutance_of_one():
    freq = np.arange(1, 129) / 256.0
    assert acutance(freq, np.ones_like(freq), PPD_100) == pytest.approx(1.0, abs=1e-12)


def test_radial_psd_shape():
    f, p = radial_psd(np.random.default_rng(0).normal(size=(64, 64)))
    assert f[0] == pytest.approx(1 / 64) and f[-1] == pytest.approx(0.5) and len(f) == len(p) == 32


def test_dead_leaves_covered_and_seeded():
    a = render_dead_leaves(64, 1, 10)
    assert set(np.unique(a)) <= {0.1, 0.7}
    assert np.array_equal(a, render_dead_leaves(64, 1, 10))

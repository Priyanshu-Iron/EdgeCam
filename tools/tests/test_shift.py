import numpy as np

from edgecam_tools.shift import estimate_shift, fit_slope, predicted_shifts


def _image(seed=1, n=256):
    rng = np.random.default_rng(seed)
    spectrum = np.fft.fft2(rng.standard_normal((n, n)))
    f = np.fft.fftfreq(n)
    mask = np.hypot(*np.meshgrid(f, f)) < 0.15
    return np.fft.ifft2(spectrum * mask).real


def _fourier_shift(img, dx, dy):
    h, w = img.shape
    ky, kx = np.meshgrid(np.fft.fftfreq(h), np.fft.fftfreq(w), indexing="ij")
    return np.fft.ifft2(np.fft.fft2(img) * np.exp(-2j * np.pi * (kx * dx + ky * dy))).real


def test_integer_shift():
    a = _image()
    b = np.roll(a, (-2, 3), axis=(0, 1))  # dy = -2, dx = 3
    dx, dy = estimate_shift(a, b)
    assert abs(dx - 3.0) < 0.05 and abs(dy + 2.0) < 0.05


def test_subpixel_shift():
    a = _image(2)
    dx, dy = estimate_shift(a, _fourier_shift(a, 0.5, 0.25))
    assert abs(dx - 0.5) < 0.1 and abs(dy - 0.25) < 0.1


def test_predicted_shifts_constant_rate():
    times = [i * 33_300_000 for i in range(4)]
    gyro = [{"timestampNs": t, "x": 0.0, "y": 0.01, "z": 0.0} for t in range(-50_000_000, 150_000_000, 5_000_000)]
    p = predicted_shifts(gyro, times, 2780.0)
    assert p.shape == (3, 2)
    assert np.allclose(np.abs(p[:, 0]), 0.926, atol=0.01)
    assert np.allclose(p[:, 1], 0.0)


def test_fit_slope():
    rng = np.random.default_rng(3)
    p = rng.standard_normal((30, 2)) * 5
    slope, r2 = fit_slope(0.3 * p, p)
    assert abs(slope - 0.3) < 0.01 and r2 > 0.99
    slope, r2 = fit_slope(0.3 * p[:, ::-1] * [1, -1], p)
    assert abs(slope - 0.3) < 0.01 and r2 > 0.99

import numpy as np

from edgecam_tools.shift import MIN_PEAK_SHARPNESS, estimate_shift, estimate_shift_quality, fit_slope, predicted_shifts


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


def test_flat_images_give_nan_not_zero():
    flat = np.full((128, 128), 7.0)
    dx, dy = estimate_shift(flat, flat)
    assert np.isnan(dx) and np.isnan(dy)
    dx, dy, sharpness = estimate_shift_quality(flat, flat)
    assert np.isnan(dx) and np.isnan(dy) and sharpness == 0.0


def test_peak_sharpness_separates_real_shifts_from_unrelated_images():
    a = _image(1)
    _, _, good = estimate_shift_quality(a, _fourier_shift(a, 2.5, -2.5))
    _, _, noisy = estimate_shift_quality(a + np.random.default_rng(5).standard_normal(a.shape) * a.std(),
                                         _fourier_shift(a, 0.3, 0.3))
    _, _, bad = estimate_shift_quality(_image(1), _image(51))
    assert good > 5 * MIN_PEAK_SHARPNESS and noisy > 2 * MIN_PEAK_SHARPNESS
    assert bad < MIN_PEAK_SHARPNESS


def test_predicted_shifts_gap():
    times = [i * 33_300_000 for i in range(6)]
    gyro = [{"timestampNs": t, "x": 0.0, "y": 0.01, "z": 0.0} for t in range(-50_000_000, 250_000_000, 5_000_000)]
    p = predicted_shifts(gyro, times, 2780.0, gap=3)
    assert p.shape == (3, 2)
    assert np.allclose(np.abs(p[:, 0]), 3 * 0.926, atol=0.03)

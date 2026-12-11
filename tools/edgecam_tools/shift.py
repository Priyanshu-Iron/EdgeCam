"""Image shift estimation and gyro prediction for the OIS check (spec 4.7)."""
import itertools

import numpy as np

MIN_PREDICTED_RMS_PX = 2.0
MIN_R_SQUARED = 0.5
NO_OIS_SLOPE = 0.8
OIS_SLOPE = 0.6


def _parabolic(left: float, centre: float, right: float) -> float:
    denominator = left - 2.0 * centre + right
    if denominator == 0.0:
        return 0.0
    return float(np.clip(0.5 * (left - right) / denominator, -0.5, 0.5))


def estimate_shift(a: np.ndarray, b: np.ndarray) -> tuple:
    """(dx, dy) of b relative to a (b(x) = a(x - d)), by phase correlation of Hann-windowed inputs, sub-pixel by a parabola."""
    a = np.asarray(a, dtype=np.float64)
    b = np.asarray(b, dtype=np.float64)
    if a.shape != b.shape:
        raise ValueError("images must have the same shape")
    h, w = a.shape
    window = np.outer(np.hanning(h), np.hanning(w))
    fa = np.fft.fft2((a - a.mean()) * window)
    fb = np.fft.fft2((b - b.mean()) * window)
    cross = fb * np.conj(fa)
    # Normalise the magnitude, but not where the spectrum is mere noise (band-limited images, camera noise).
    magnitude = np.abs(cross)
    cross /= magnitude + 0.05 * magnitude.max() + 1e-12
    corr = np.fft.ifft2(cross).real
    py, px = np.unravel_index(int(np.argmax(corr)), corr.shape)
    dx = px + _parabolic(corr[py, (px - 1) % w], corr[py, px], corr[py, (px + 1) % w])
    dy = py + _parabolic(corr[(py - 1) % h, px], corr[py, px], corr[(py + 1) % h, px])
    if dx > w / 2:
        dx -= w
    if dy > h / 2:
        dy -= h
    return float(dx), float(dy)


def predicted_shifts(gyro: list, frame_times_ns: list, focal_px: float) -> np.ndarray:
    """Shape (n-1, 2): focal_px x integral of (wy, wx) between consecutive frame times (trapezoidal; rad/s, ns timestamps)."""
    n = len(frame_times_ns)
    out = np.zeros((max(n - 1, 0), 2))
    if n < 2 or not gyro:
        return out
    samples = sorted(gyro, key=lambda s: s["timestampNs"])
    t = np.array([s["timestampNs"] for s in samples], dtype=np.float64)
    wx = np.array([s["x"] for s in samples], dtype=np.float64)
    wy = np.array([s["y"] for s in samples], dtype=np.float64)
    for i in range(n - 1):
        t0, t1 = float(frame_times_ns[i]), float(frame_times_ns[i + 1])
        inside = t[(t > t0) & (t < t1)]
        grid = np.concatenate(([t0], inside, [t1]))
        gy = np.interp(grid, t, wy)
        gx = np.interp(grid, t, wx)
        dt = np.diff(grid) * 1e-9
        out[i, 0] = focal_px * float(np.sum(0.5 * (gy[1:] + gy[:-1]) * dt))
        out[i, 1] = focal_px * float(np.sum(0.5 * (gx[1:] + gx[:-1]) * dt))
    return out


def fit_slope(measured: np.ndarray, predicted: np.ndarray) -> tuple:
    """Best (slope, r_squared) of measured against predicted over the 8 axis swaps and sign flips of predicted.

    Least squares through the origin; r_squared = 1 - residual / sum of squares of measured. Only positive slopes are considered."""
    m = np.asarray(measured, dtype=np.float64).reshape(-1, 2)
    p = np.asarray(predicted, dtype=np.float64).reshape(-1, 2)
    total = float(np.sum(m * m))
    best = (0.0, 0.0)
    best_found = False
    for swap, sx, sy in itertools.product((False, True), (1.0, -1.0), (1.0, -1.0)):
        q = (p[:, ::-1] if swap else p) * np.array([sx, sy])
        denominator = float(np.sum(q * q))
        if denominator == 0.0 or total == 0.0:
            continue
        slope = float(np.sum(m * q)) / denominator
        if slope <= 0.0:
            continue
        r2 = 1.0 - float(np.sum((m - slope * q) ** 2)) / total
        if not best_found or r2 > best[1]:
            best, best_found = (slope, r2), True
    return best


def ois_verdict(slope: float, r_squared: float, predicted_rms_px: float) -> tuple:
    if predicted_rms_px < MIN_PREDICTED_RMS_PX:
        return "inconclusive", "hand motion too small"
    if r_squared < MIN_R_SQUARED:
        return "inconclusive", "image shift does not track the gyro"
    if slope >= NO_OIS_SLOPE:
        return "does_not_work", None
    if slope < OIS_SLOPE:
        return "works", None
    return "inconclusive", "slope between thresholds"

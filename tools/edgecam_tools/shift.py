"""Image shift estimation and gyro prediction for the OIS check (spec 4.7)."""
import itertools

import numpy as np

MIN_PREDICTED_RMS_PX = 2.0
MIN_R_SQUARED = 0.5
NO_OIS_SLOPE = 0.8
MAX_WORKING_RATIO = 0.4  # measured RMS shift / predicted RMS shift below this: the lens removes most of the hand motion
MIN_PAIRS = 20
# Peak sharpness = (peak - mean) / std of the correlation surface outside an 11x11 window around the peak. On synthetic
# band-limited textures it is 120-133 clean, about 60 at noise equal to the signal's own std, and 5-7 for unrelated
# images or pure noise, so 10 separates a real correlation peak from a failed estimate with a wide margin.
MIN_PEAK_SHARPNESS = 10.0
SIDELOBE_EXCLUDE = 5


def _parabolic(left: float, centre: float, right: float) -> float:
    denominator = left - 2.0 * centre + right
    if denominator == 0.0:
        return 0.0
    return float(np.clip(0.5 * (left - right) / denominator, -0.5, 0.5))


def estimate_shift_quality(a: np.ndarray, b: np.ndarray) -> tuple:
    """(dx, dy, sharpness) of b relative to a (b(x) = a(x - d)), by phase correlation of Hann-windowed inputs,
    sub-pixel by a parabola. Degenerate input (flat image, no correlation) gives (nan, nan, 0.0), never (0, 0)."""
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
    peak_magnitude = float(magnitude.max())
    if not np.isfinite(peak_magnitude) or peak_magnitude <= 1e-9:
        return float("nan"), float("nan"), 0.0
    cross /= magnitude + 0.05 * peak_magnitude + 1e-12
    corr = np.fft.ifft2(cross).real
    py, px = np.unravel_index(int(np.argmax(corr)), corr.shape)
    mask = np.ones(corr.shape, dtype=bool)
    rows = (py + np.arange(-SIDELOBE_EXCLUDE, SIDELOBE_EXCLUDE + 1)) % h
    cols = (px + np.arange(-SIDELOBE_EXCLUDE, SIDELOBE_EXCLUDE + 1)) % w
    mask[np.ix_(rows, cols)] = False
    side = corr[mask]
    spread = float(side.std()) if side.size else 0.0
    if spread <= 0.0 or not np.isfinite(spread):
        return float("nan"), float("nan"), 0.0
    sharpness = float((corr[py, px] - side.mean()) / spread)
    dx = px + _parabolic(corr[py, (px - 1) % w], corr[py, px], corr[py, (px + 1) % w])
    dy = py + _parabolic(corr[(py - 1) % h, px], corr[py, px], corr[(py + 1) % h, px])
    if dx > w / 2:
        dx -= w
    if dy > h / 2:
        dy -= h
    return float(dx), float(dy), sharpness


def estimate_shift(a: np.ndarray, b: np.ndarray) -> tuple:
    """(dx, dy) of b relative to a; (nan, nan) when the estimate is degenerate."""
    dx, dy, _ = estimate_shift_quality(a, b)
    return dx, dy


def predicted_shifts(gyro: list, frame_times_ns: list, focal_px: float, gap: int = 1) -> np.ndarray:
    """Shape (n-gap, 2): focal_px x integral of (wy, wx) from frame i to frame i+gap (trapezoidal; rad/s, ns timestamps)."""
    n = len(frame_times_ns)
    out = np.zeros((max(n - gap, 0), 2))
    if n <= gap or not gyro:
        return out
    samples = sorted(gyro, key=lambda s: s["timestampNs"])
    t = np.array([s["timestampNs"] for s in samples], dtype=np.float64)
    wx = np.array([s["x"] for s in samples], dtype=np.float64)
    wy = np.array([s["y"] for s in samples], dtype=np.float64)
    for i in range(n - gap):
        t0, t1 = float(frame_times_ns[i]), float(frame_times_ns[i + gap])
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


def ois_verdict(slope: float, r_squared: float, predicted_rms_px: float, rms_ratio: float, pairs: int) -> tuple:
    """Spec 4.7 as amended 2026-12-11. The ratio of measured to predicted RMS shift decides `works`: r^2 cannot be high
    when the lens removes the motion, because the measured shift is then mostly noise."""
    if predicted_rms_px < MIN_PREDICTED_RMS_PX:
        return "inconclusive", "hand motion too small"
    if pairs < MIN_PAIRS:
        return "inconclusive", "too few usable frame pairs"
    if rms_ratio < MAX_WORKING_RATIO:
        return "works", None
    if r_squared >= MIN_R_SQUARED:
        if slope >= NO_OIS_SLOPE:
            return "does_not_work", None
        return "inconclusive", "slope between thresholds"
    return "inconclusive", "image shift does not track the gyro"

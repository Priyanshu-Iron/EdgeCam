"""Noise model fit, noise shape and correlation factor (calibration spec sections 6.5 and 6.6)."""
from dataclasses import dataclass

import numpy as np

from . import stats

_SIGMA_FLOOR = 0.25  # DN; keeps quantised, noise-free blocks from making every pixel an outlier


@dataclass
class Bin:
    signal: float
    variance: float
    blocks: int


def _robust_outliers(means: np.ndarray, axes: tuple) -> np.ndarray:
    """True where a value is more than 8 robust sigma from the median over `axes`."""
    med = np.median(means, axis=axes, keepdims=True)
    mad = np.median(np.abs(means - med), axis=axes, keepdims=True)
    sigma = np.maximum(1.4826 * mad, _SIGMA_FLOOR)
    return np.abs(means - med) > 8.0 * sigma


def _detrended(planes: np.ndarray, blacks: np.ndarray) -> np.ndarray:
    x = np.asarray(planes, dtype=np.float64) - np.asarray(blacks, dtype=np.float64).reshape(-1, 1, 1)
    frame_means = x.mean(axis=(1, 2))
    return x - (frame_means - frame_means.mean()).reshape(-1, 1, 1)


def block_stats(planes: np.ndarray, blacks: np.ndarray, white: float, block: int = 32) -> tuple[np.ndarray, np.ndarray]:
    """Per kept block: mean signal above black and mean temporal variance (detrended). Works in bands of block rows so a
    full-size stack never needs more than one band as float64."""
    planes = np.asarray(planes)
    n, h, w = planes.shape
    if n < 2:
        raise ValueError("block_stats needs at least 2 frames")
    hb, wb = h // block, w // block
    raw = planes[:, :hb * block, :wb * block]
    blacks = np.asarray(blacks, dtype=np.float64).reshape(-1)
    frame_means = raw.mean(axis=(1, 2), dtype=np.float64) - blacks
    shift = (frame_means - frame_means.mean()).reshape(-1, 1, 1)
    black3 = blacks.reshape(-1, 1, 1)
    clip_level = 0.95 * white
    means = np.empty((hb, wb))
    variances = np.empty((hb, wb))
    keep = np.empty((hb, wb), dtype=bool)
    band = 4
    for r0 in range(0, hb, band):
        r1 = min(hb, r0 + band)
        rows = r1 - r0
        chunk = raw[:, r0 * block:r1 * block].astype(np.float64)
        clipped = (chunk >= clip_level).reshape(n, rows, block, wb, block).any(axis=(0, 2, 4))
        x = chunk - black3 - shift
        mean_b = x.mean(axis=0).reshape(rows, block, wb, block).transpose(0, 2, 1, 3)
        var_b = x.var(axis=0, ddof=1).reshape(rows, block, wb, block).transpose(0, 2, 1, 3)
        hot = _robust_outliers(mean_b, (2, 3)).any(axis=(2, 3))
        means[r0:r1] = mean_b.mean(axis=(2, 3))
        variances[r0:r1] = var_b.mean(axis=(2, 3))
        keep[r0:r1] = ~(clipped | hot)
    return means[keep], variances[keep]


def bin_points(s: np.ndarray, v: np.ndarray, value_range: float, bins: int = 24, min_blocks: int = 8) -> list[Bin]:
    s = np.asarray(s, dtype=np.float64)
    v = np.asarray(v, dtype=np.float64)
    out: list[Bin] = []

    def add(mask: np.ndarray) -> None:
        if int(mask.sum()) >= min_blocks:
            out.append(Bin(float(s[mask].mean()), float(np.median(v[mask])), int(mask.sum())))

    add(s < 1.0)
    top = 0.9 * value_range
    if top > 1.0:
        edges = np.logspace(0.0, np.log10(top), bins + 1)
        for i in range(bins):
            hi = edges[i + 1]
            mask = (s >= edges[i]) & ((s <= hi) if i == bins - 1 else (s < hi))
            add(mask)
    return out


def usable_bins(points: list[Bin]) -> list[Bin]:
    """The bins fit_linear actually fits: finite variance above 0."""
    return [p for p in points if p.variance > 0 and np.isfinite(p.variance)]


def signal_range(points: list[Bin]) -> tuple[float, float] | None:
    """Signal span of the usable bins with signal >= 0 (the darkest bin can sit at or below 0). None if there are none."""
    s = [p.signal for p in usable_bins(points) if p.signal >= 0]
    return (float(min(s)), float(max(s))) if s else None


def fit_linear(points: list[Bin]) -> tuple[float, float, float] | None:
    pts = usable_bins(points)
    if len(pts) < 3:
        return None
    s = np.array([p.signal for p in pts])
    v = np.array([p.variance for p in pts])
    wt = 1.0 / (v * v)
    sw, ss, sv = wt.sum(), (wt * s).sum(), (wt * v).sum()
    sss, ssv = (wt * s * s).sum(), (wt * s * v).sum()
    det = sw * sss - ss * ss
    if det > 0:
        a = (sw * ssv - ss * sv) / det
        b = (sss * sv - ss * ssv) / det
    else:
        a, b = 0.0, sv / sw
    if a < 0:
        a, b = 0.0, sv / sw
    elif b < 0:
        a, b = ssv / sss, 0.0
    a, b = max(a, 0.0), max(b, 0.0)
    rms = float(np.sqrt(np.mean(((a * s + b - v) / v) ** 2)))
    return float(a), float(b), rms


def fit_quality(rms_relative: float) -> str:
    if rms_relative <= 0.10:
        return "good"
    if rms_relative <= 0.20:
        return "fair"
    return "poor"


def raised_cosine(n: int = 16) -> np.ndarray:
    x = np.arange(n)
    return 0.5 - 0.5 * np.cos(2 * np.pi * (x + 0.5) / n)


def radial_bins(n: int = 16) -> np.ndarray:
    k = np.fft.fftfreq(n, d=1.0 / n).astype(int)
    r2 = k[:, None] ** 2 + k[None, :] ** 2
    # bin j = min(7, floor(r / sqrt 2)), done in integers: j = number of t in 1..7 with r^2 >= 2 t^2
    return sum((r2 >= 2 * t * t).astype(int) for t in range(1, 8))


def temporal_noise(planes: np.ndarray) -> np.ndarray:
    p = np.asarray(planes, dtype=np.float64)
    return (p[:-1] - p[1:]) / np.sqrt(2.0)


def _tiles(noise: np.ndarray, n: int = 16, crop: bool = True) -> np.ndarray:
    noise = np.asarray(noise, dtype=np.float64)
    noise = noise.reshape((-1,) + noise.shape[-2:])
    _, h, w = noise.shape
    y0, y1, x0, x1 = (h // 4, h - h // 4, w // 4, w - w // 4) if crop else (0, h, 0, w)
    ny, nx = (y1 - y0) // n, (x1 - x0) // n
    if ny < 1 or nx < 1:
        raise ValueError("plane too small for noise tiles")
    c = noise[:, y0:y0 + ny * n, x0:x0 + nx * n]
    t = c.reshape(-1, ny, n, nx, n).transpose(0, 1, 3, 2, 4).reshape(-1, n, n)
    return t - t.mean(axis=(1, 2), keepdims=True)


def central_region(plane_stack: np.ndarray) -> np.ndarray:
    """The central 50% that _tiles uses, so a caller can crop before differencing and pass crop=False."""
    h, w = plane_stack.shape[-2:]
    return plane_stack[..., h // 4:h - h // 4, w // 4:w - w // 4]


def noise_shape(noise: np.ndarray, crop: bool = True) -> tuple[list[float], float]:
    """noise: (m, h, w), or any leading dims (e.g. planes x m) flattened together. crop=False when already central."""
    t = _tiles(noise, crop=crop)
    n = t.shape[1]
    w = raised_cosine(n)
    window = w[:, None] * w[None, :]
    power_sum = np.zeros((n, n))
    for i in range(0, t.shape[0], 4096):  # chunked so the complex spectra of every tile never exist at once
        power_sum += (np.abs(np.fft.fft2(t[i:i + 4096] * window)) ** 2).sum(axis=0)
    sigma2 = float((t ** 2).mean())
    bins = radial_bins(n)
    mean_power = power_sum / t.shape[0]
    norm = (w ** 2).sum() ** 2 * sigma2
    shape = [float(mean_power[bins == j].mean() / norm) for j in range(8)]
    return shape, sigma2


def correlation_factor(noise: np.ndarray) -> float:
    x = np.asarray(noise, dtype=np.float64)
    x = x.reshape((-1,) + x.shape[-2:])
    m, h, w = x.shape
    h2, w2 = h // 2 * 2, w // 2 * 2
    b = x[:, :h2, :w2].reshape(m, h2 // 2, 2, w2 // 2, 2).mean(axis=(2, 4))
    sigma2 = x.var()
    if sigma2 <= 0:
        return 1.0
    return float(b.var() / (sigma2 / 4.0))


def dark_stats(planes: np.ndarray, blacks: np.ndarray) -> tuple[float, float]:
    planes = np.asarray(planes)
    n, h, w = planes.shape
    blacks = np.asarray(blacks, dtype=np.float64).reshape(-1)
    frame_means = planes.mean(axis=(1, 2), dtype=np.float64) - blacks
    shift = (frame_means - frame_means.mean()).reshape(-1, 1, 1)
    black3 = blacks.reshape(-1, 1, 1)
    mean = np.empty((h, w))
    var = np.empty((h, w))
    band = 128
    for r0 in range(0, h, band):
        x = planes[:, r0:r0 + band].astype(np.float64) - black3 - shift
        mean[r0:r0 + band] = x.mean(axis=0)
        var[r0:r0 + band] = x.var(axis=0, ddof=1)
    ok = ~_robust_outliers(mean, (0, 1))
    if not ok.any():
        ok = np.ones_like(ok)
    return float(var[ok].mean()), float(mean[ok].mean())


def hal_predicted_variance(noise_profile: list[float], position: int, signal_dn: float, value_range: float) -> float:
    return stats.predicted_variance_dn(noise_profile[2 * position], noise_profile[2 * position + 1], signal_dn, value_range)

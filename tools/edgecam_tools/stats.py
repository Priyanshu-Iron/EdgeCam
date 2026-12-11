"""Same definitions as com.edgecam.core.stats.RawStats. Planes are 2D integer arrays (rows, columns)."""
import math

import numpy as np


def _int(plane):
    return np.asarray(plane).astype(np.int64)


def mean(plane) -> float:
    a = _int(plane)
    return int(a.sum()) / a.size


def temporal_variance(planes) -> float:
    """Mean over pixels of the unbiased per-pixel variance across frames. Needs at least 2 planes."""
    if len(planes) < 2:
        raise ValueError("temporal_variance needs at least 2 planes")
    stack = np.stack([_int(p) for p in planes])
    n = stack.shape[0]
    total = stack.sum(axis=0)
    total_sq = (stack * stack).sum(axis=0)
    # n * sumSq - sum^2 is exactly n * (n - 1) * unbiased variance, computed in integers.
    per_pixel = (n * total_sq - total * total).astype(np.float64) / (n * (n - 1))
    return float(per_pixel.sum() / per_pixel.size)


def temporal_variance_detrended(planes) -> float:
    """temporal_variance after removing each frame's mean offset (flicker). Needs at least 2 planes."""
    if len(planes) < 2:
        raise ValueError("temporal_variance_detrended needs at least 2 planes")
    stack = np.stack([_int(p) for p in planes]).astype(np.float64)
    n = stack.shape[0]
    means = np.array([mean(p) for p in planes])
    shifts = means - means.mean()
    adjusted = stack - shifts.reshape((n,) + (1,) * (stack.ndim - 1))
    per_pixel = ((adjusted - adjusted.mean(axis=0)) ** 2).sum(axis=0) / (n - 1)
    return float(per_pixel.sum() / per_pixel.size)


def neighbour_correlation(a, b, dx: int, dy: int) -> float:
    """Pearson correlation of d = a - b with d shifted by (dx, dy). NaN if d has zero variance."""
    d = _int(a) - _int(b)
    h, w = d.shape
    y0, y1 = max(0, -dy), min(h, h - dy)
    x0, x1 = max(0, -dx), min(w, w - dx)
    if y1 <= y0 or x1 <= x0:
        return math.nan
    p = d[y0:y1, x0:x1]
    q = d[y0 + dy:y1 + dy, x0 + dx:x1 + dx]
    n = p.size
    sx, sy = int(p.sum()), int(q.sum())
    sxx, syy, sxy = int((p * p).sum()), int((q * q).sum()), int((p * q).sum())
    var_x = n * sxx - sx * sx  # exact Python integers
    var_y = n * syy - sy * sy
    if var_x == 0 or var_y == 0:
        return math.nan
    cov = n * sxy - sx * sy
    return float(cov) / (math.sqrt(var_x) * math.sqrt(var_y))


def empty_bin_share(planes) -> float:
    """Share of integer values with no samples between the 1st and 99th percentile (nearest rank, inclusive) of all planes pooled."""
    values = np.concatenate([_int(p).ravel() for p in planes])
    total = values.size
    if total == 0:
        return math.nan
    lo = int(values.min())
    hist = np.bincount(values - lo)
    rank_low = (total + 99) // 100
    rank_high = (99 * total + 99) // 100
    cumulative = np.cumsum(hist)
    p1 = int(np.searchsorted(cumulative, rank_low, side="left"))
    p99 = int(np.searchsorted(cumulative, rank_high, side="left"))
    return float((hist[p1:p99 + 1] == 0).sum()) / (p99 - p1 + 1)


def _lower_median(values) -> int:
    a = np.sort(np.asarray(values).astype(np.int64).ravel())
    return int(a[(a.size - 1) // 2])


def robust_sigma(values) -> float:
    """1.4826 times the median absolute deviation."""
    a = np.asarray(values).astype(np.int64).ravel()
    median = _lower_median(a)
    return 1.4826 * _lower_median(np.abs(a - median))


def hot_pixel_count(planes, sigmas: float = 8.0) -> int:
    """Pixels whose temporal median exceeds the median of all temporal medians by more than sigmas * max(robust_sigma, 0.5)."""
    stack = np.sort(np.stack([_int(p) for p in planes]), axis=0)
    medians = stack[(stack.shape[0] - 1) // 2].ravel()
    centre = _lower_median(medians)
    threshold = centre + sigmas * max(robust_sigma(medians), 0.5)
    return int((medians > threshold).sum())


def predicted_variance_dn(s: float, o: float, signal_dn: float, value_range: float) -> float:
    return (s * (signal_dn / value_range) + o) * value_range * value_range

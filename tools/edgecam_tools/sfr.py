"""Slanted-edge MTF (spec 9.1; the ISO 12233 e-SFR method as published)."""
import math

import numpy as np

MIN_ANGLE, MAX_ANGLE = 1.0, 20.0
OVERSAMPLE = 4
CORRECTION_CAP = 10.0
FREQ_MAX = 1.0


class EdgeError(ValueError):
    pass


def luminance(rgb: np.ndarray) -> np.ndarray:
    rgb = np.asarray(rgb, dtype=np.float64)
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def srgb_to_linear(rgb8: np.ndarray) -> np.ndarray:
    c = np.asarray(rgb8, dtype=np.float64) / 255.0
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def _hamming(n: np.ndarray, length: int) -> np.ndarray:
    """Hamming window over index n in [0, length - 1]; zero outside."""
    w = 0.54 - 0.46 * np.cos(2 * np.pi * n / (length - 1))
    return np.where((n >= 0) & (n <= length - 1), w, 0.0)


def _centroids(roi: np.ndarray, window_line: tuple[float, float] | None) -> np.ndarray:
    d = (roi[:, 2:] - roi[:, :-2]) * 0.5  # derivative [-0.5, 0, 0.5], columns 1 .. w - 2
    # |d| for a clean edge; taking the edge's own polarity instead keeps zero-mean noise from pulling the centroid to the middle of the row
    d = d * (1.0 if d.sum() >= 0 else -1.0)
    d = np.where(d > 0, d, 0.0)
    x = np.arange(1, roi.shape[1] - 1, dtype=np.float64)
    if window_line is not None:
        m, c = window_line
        centre = m * np.arange(roi.shape[0]) + c
        d = d * _hamming(x[None, :] - centre[:, None] + (roi.shape[1] - 1) / 2.0, roi.shape[1])
    s = d.sum(axis=1)
    if not np.all(s > 0):
        raise EdgeError("no edge found: a row has no gradient")
    return (d * x[None, :]).sum(axis=1) / s


def _fit_line(roi: np.ndarray, window_line):
    c = _centroids(roi, window_line)
    m, b = np.polyfit(np.arange(roi.shape[0], dtype=np.float64), c, 1)
    return float(m), float(b)


def _check_angle(m: float) -> float:
    angle = math.degrees(math.atan(abs(m)))
    if not MIN_ANGLE <= angle <= MAX_ANGLE:
        raise EdgeError(f"edge angle {angle:.2f} degrees is outside {MIN_ANGLE:g} to {MAX_ANGLE:g}")
    return angle


def edge_mtf(roi: np.ndarray) -> dict:
    """MTF of the single edge in `roi` (h, w): {"freq": cycles/px, "mtf", "angle_deg", "transposed",
    "esf": the edge spread function in quarter-pixel bins}."""
    img = np.asarray(roi, dtype=np.float64)
    if img.ndim != 2 or min(img.shape) < 16:
        raise EdgeError("region too small or not a single plane")
    transposed = bool(np.abs(np.diff(img, axis=0)).sum() > np.abs(np.diff(img, axis=1)).sum())
    if transposed:
        img = img.T
    h, w = img.shape
    m, c = _fit_line(img, None)
    _check_angle(m)
    m, c = _fit_line(img, (m, c))
    angle = _check_angle(m)

    cos_t = math.cos(math.atan(m))
    rows, cols = np.mgrid[0:h, 0:w]
    dist = (cols - (m * rows + c)) * cos_t
    half = (w / 2.0 - 2.0) * cos_t
    k = np.round(dist * OVERSAMPLE).astype(np.int64)
    kmax = int(math.floor(half * OVERSAMPLE))
    keep = (k >= -kmax) & (k <= kmax)
    idx = k[keep] + kmax
    nbin = 2 * kmax + 1
    cnt = np.bincount(idx, minlength=nbin).astype(np.float64)
    tot = np.bincount(idx, weights=img[keep], minlength=nbin)
    filled = cnt > 0
    if filled.sum() < 8:
        raise EdgeError("edge spread function has too few samples")
    esf = np.interp(np.arange(nbin), np.flatnonzero(filled), tot[filled] / cnt[filled])

    lsf = (esf[2:] - esf[:-2]) * 0.5
    n = lsf.size
    a = np.abs(lsf)
    if a.sum() <= 0:
        raise EdgeError("no edge found: flat spread function")
    centroid = float((a * np.arange(n)).sum() / a.sum())
    lsf = lsf * _hamming(np.arange(n) - centroid + (n - 1) / 2.0, n)
    spec = np.abs(np.fft.rfft(lsf))
    if spec[0] <= 0:
        raise EdgeError("no edge found: empty line spread function")
    freq = np.arange(spec.size) / (n / OVERSAMPLE)
    mtf = spec / spec[0]
    mtf = mtf / np.maximum(np.sinc(2.0 * freq / OVERSAMPLE), 1.0 / CORRECTION_CAP)
    sel = freq <= FREQ_MAX
    return {"freq": freq[sel], "mtf": mtf[sel], "angle_deg": angle, "transposed": transposed, "esf": esf}


def mtf50(freq: np.ndarray, mtf: np.ndarray) -> float | None:
    """First frequency where the MTF falls below 0.5, linearly interpolated; None if it never does."""
    freq = np.asarray(freq, dtype=np.float64)
    mtf = np.asarray(mtf, dtype=np.float64)
    below = np.flatnonzero(mtf < 0.5)
    if below.size == 0:
        return None
    i = int(below[0])
    if i == 0:
        return float(freq[0])
    f0, f1, m0, m1 = freq[i - 1], freq[i], mtf[i - 1], mtf[i]
    return float(f0 + (m0 - 0.5) / (m0 - m1) * (f1 - f0))


def render_slanted_edge(width: int, height: int, angle_deg: float, sigma_px: float, lo: float, hi: float,
                        supersample: int = 16) -> np.ndarray:
    """Gaussian-blurred step (lo left, hi right), box-averaged per pixel; the edge crosses the centre, `angle_deg` from vertical."""
    t = math.tan(math.radians(angle_deg))
    cos_t = math.cos(math.radians(angle_deg))
    off = (np.arange(supersample) + 0.5) / supersample - 0.5
    ys = (np.arange(height)[:, None] + off[None, :]).reshape(-1)
    xs = (np.arange(width)[:, None] + off[None, :]).reshape(-1)
    d = (xs[None, :] - (width / 2.0 - 0.5) - t * (ys[:, None] - (height / 2.0 - 0.5))) * cos_t
    z = np.linspace(-9.0, 9.0, 8193)
    cdf = 0.5 * (1.0 + np.array([math.erf(v / math.sqrt(2.0)) for v in z]))
    v = lo + (hi - lo) * np.interp(d / sigma_px, z, cdf)
    return v.reshape(height, supersample, width, supersample).mean(axis=(1, 3))

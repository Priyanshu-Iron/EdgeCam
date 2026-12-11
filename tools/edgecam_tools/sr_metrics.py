"""Grating ratio, flat-region noise and linear RGB reading for the super-resolution evaluation (spec 9.3)."""
from pathlib import Path

import numpy as np
import tifffile


def _crop(plane: np.ndarray, roi: tuple[int, int, int, int]) -> np.ndarray:
    x0, y0, w, h = roi
    return np.asarray(plane, dtype=np.float64)[y0:y0 + h, x0:x0 + w]


def grating_amplitude(plane: np.ndarray, roi: tuple[int, int, int, int], f: float) -> float:
    """Mean over rows of |sum_x w v exp(-2 pi i f x)| * 2 / sum w; v the row minus its mean, w a Hann window; f in cycles per pixel."""
    r = _crop(plane, roi)
    n = r.shape[1]
    w = np.hanning(n + 2)[1:-1]  # symmetric Hann without zero end points
    v = r - r.mean(axis=1, keepdims=True)
    kernel = w * np.exp(-2j * np.pi * f * np.arange(n))
    return float(np.mean(np.abs(v @ kernel)) * 2.0 / w.sum())


def grating_ratio(plane: np.ndarray, roi: tuple[int, int, int, int], f_true: float, f_alias: float) -> float:
    """A(f_true) / (A(f_true) + A(f_alias))."""
    a = grating_amplitude(plane, roi, f_true)
    b = grating_amplitude(plane, roi, f_alias)
    return a / (a + b) if a + b > 0 else 0.0


def flat_noise(y: np.ndarray, roi: tuple[int, int, int, int], downsample2: bool) -> float:
    """Standard deviation of Y over a flat region, after a 2x2 box downsample on 2x grids."""
    r = _crop(y, roi)
    if downsample2:
        h, w = (r.shape[0] // 2) * 2, (r.shape[1] // 2) * 2
        r = r[:h, :w].reshape(h // 2, 2, w // 2, 2).mean(axis=(1, 3))
    return float(r.std())


def read_linear_rgb(path: Path) -> np.ndarray:
    """16-bit RGB TIFF -> float (h, w, 3) in [0, 1]."""
    a = tifffile.imread(path)
    if a.ndim != 3 or a.shape[2] != 3 or a.dtype != np.uint16:
        raise ValueError(f"{path}: expected a 16-bit RGB image, got {a.dtype} {a.shape}")
    return a.astype(np.float64) / 65535.0

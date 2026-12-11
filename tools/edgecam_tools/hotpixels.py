"""Hot pixel detection and fit (spec 6.7) and the HAL hot pixel verdict."""
from dataclasses import dataclass

import math

import numpy as np

from .calib_store import HOT_PIXEL_DTYPE

SIGMA_FLOOR = 0.5


@dataclass
class DarkSet:
    iso: int
    exposure_ns: int
    frames: np.ndarray  # (n, H, W) uint16 full Bayer
    blacks: np.ndarray  # (n, 4) CFA position order


def _plane_view(a, p):
    return a[..., p // 2::2, p % 2::2]


def excess_map(ds: DarkSet):
    """Excess of each pixel's temporal median (black removed) over its plane's median, and robust sigma per plane."""
    frames = np.asarray(ds.frames)
    blacks = np.asarray(ds.blacks, dtype=np.float32)
    n, h, w = frames.shape
    excess = np.zeros((h, w), dtype=np.float32)
    sigma = np.zeros(4, dtype=np.float64)
    for p in range(4):
        view = _plane_view(frames, p)
        med = np.empty(view.shape[1:], dtype=np.float32)
        for r0 in range(0, med.shape[0], 128):  # row bands: a full-size float32 copy of the stack is never made
            band = view[:, r0:r0 + 128].astype(np.float32) - blacks[:, p][:, None, None]
            med[r0:r0 + 128] = np.median(band, axis=0)
        centre = np.median(med)
        sigma[p] = max(1.4826 * np.median(np.abs(med - centre)), SIGMA_FLOOR)
        excess[p // 2::2, p % 2::2] = med - centre
    return excess, sigma


def _candidates(ds: DarkSet, sigma: float):
    excess, sig = excess_map(ds)
    thr = np.zeros_like(excess)
    for p in range(4):
        thr[p // 2::2, p % 2::2] = sigma * sig[p]
    return excess, excess > thr


def hot_count(ds: DarkSet, sigma: float = 8.0) -> int:
    return int(_candidates(ds, sigma)[1].sum())


def candidate_mask(ds: DarkSet, sigma: float = 8.0) -> np.ndarray:
    return _candidates(ds, sigma)[1]


def excess_at(ds: DarkSet, ys: np.ndarray, xs: np.ndarray) -> np.ndarray:
    return excess_map(ds)[0][ys, xs]


def fit_records(ys: np.ndarray, xs: np.ndarray, excess_per_set: np.ndarray, isos, exposures_ns) -> np.ndarray:
    """excess_per_set: (k, sets) raw excess at the candidates. Normalises by iso / 100 and fits offset + rate * t."""
    t = np.array([e / 1e9 for e in exposures_ns])
    scale = np.array([100.0 / i for i in isos])
    y100 = np.asarray(excess_per_set) * scale[None, :]
    out = np.zeros(len(ys), dtype=HOT_PIXEL_DTYPE)
    out["x"], out["y"] = xs, ys
    if len(ys):
        if np.ptp(t) > 0:
            design = np.stack([np.ones_like(t), t], axis=1)
            coef, *_ = np.linalg.lstsq(design, y100.T, rcond=None)
            offset, rate = coef[0], coef[1]
        else:
            offset, rate = y100.mean(axis=1), np.zeros(len(ys))
        out["offsetDn100"] = np.maximum(offset, 0)
        out["rateDnPerS100"] = np.maximum(rate, 0)
    return out


def detect_and_fit(sets, sigma: float = 8.0) -> np.ndarray:
    if not sets:
        return np.zeros(0, dtype=HOT_PIXEL_DTYPE)
    excesses, mask = [], None
    for ds in sets:
        e, c = _candidates(ds, sigma)
        excesses.append(e)
        mask = c if mask is None else (mask | c)
    ys, xs = np.nonzero(mask)  # row-major: sorted by (y, x)
    ex = np.stack([e[ys, xs] for e in excesses], axis=1)
    return fit_records(ys, xs, ex, [ds.iso for ds in sets], [ds.exposure_ns for ds in sets])


_HAL_MIN_COUNT = 20
_HAL_MAX_DARK_SIGNAL_DN = 19.0


def hal_hot_pixel_verdict(off_count: int, on_count: int, dark_signal_dn: float):
    """Port of core HotPixelVerdict.evaluate: same thresholds, same order, same reason strings."""
    if off_count < 0:
        raise ValueError(f"offCount must be non-negative: {off_count}")
    if on_count < 0:
        raise ValueError(f"onCount must be non-negative: {on_count}")
    if not math.isfinite(dark_signal_dn):
        return "inconclusive", "measurement invalid"
    if dark_signal_dn > _HAL_MAX_DARK_SIGNAL_DN:
        return "inconclusive", "dark frames are not dark"
    off, on = int(off_count), int(on_count)
    if off >= _HAL_MIN_COUNT and off >= 2 * on:
        return "works", None
    if off >= _HAL_MIN_COUNT and on >= _HAL_MIN_COUNT and 5 * abs(off - on) <= max(off, on):
        return "does_not_work", None
    if off < _HAL_MIN_COUNT and on < _HAL_MIN_COUNT:
        return "inconclusive", "too few hot pixels to compare"
    return "inconclusive", "difference between thresholds"

"""Texture MTF by the dead-leaves power-spectrum method with noise subtraction, and CPIQ acutance (spec 9.2)."""
import math

import numpy as np

PPD_100 = 1.0 / math.degrees(math.atan(0.254 / 600.0))
PRINT_VIEW_DEGREES = math.degrees(2.0 * math.atan(100.0 / 400.0))
FIT_MAX = 0.04
BETA_BAND = (2.0, 0.25)  # lower bound in 1 / L, upper bound in cycles per pixel


def csf(v_cpd: np.ndarray) -> np.ndarray:
    v = np.asarray(v_cpd, dtype=np.float64)
    return 75.0 * v**0.8 * np.exp(-0.2 * v) / 34.05


def ppd_print(image_height_px: int) -> float:
    return image_height_px / PRINT_VIEW_DEGREES


def radial_psd(patch: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Hann-windowed power spectrum of a square patch, averaged in radial bins of width 1/L from 1/L to 0.5."""
    p = np.asarray(patch, dtype=np.float64)
    if p.ndim != 2 or p.shape[0] != p.shape[1]:
        raise ValueError("patch must be square")
    n = p.shape[0]
    w1 = np.hanning(n + 2)[1:-1]
    w = np.outer(w1, w1)
    f = np.fft.fftfreq(n)
    r = np.hypot(f[:, None], f[None, :])
    psd = np.abs(np.fft.fft2((p - p.mean()) * w)) ** 2 / (w**2).sum()
    k = np.rint(r * n).astype(np.int64)
    nb = n // 2
    sel = (k >= 1) & (k <= nb)
    sums = np.bincount(k[sel], weights=psd[sel], minlength=nb + 1)[1:]
    cnts = np.bincount(k[sel], minlength=nb + 1)[1:]
    return np.arange(1, nb + 1) / n, sums / np.maximum(cnts, 1)


def fit_beta(target: np.ndarray) -> float:
    """-slope of log PSD against log f over [2/L, 0.25] cycles per pixel."""
    f, p = radial_psd(target)
    sel = (f >= BETA_BAND[0] / target.shape[0] - 1e-12) & (f <= BETA_BAND[1]) & (p > 0)
    slope = np.polyfit(np.log(f[sel]), np.log(p[sel]), 1)[0]
    return float(-slope)


def texture_mtf(patch, flat, beta: float, scale: float = 1, noise_psd=None) -> tuple[np.ndarray, np.ndarray]:
    """(freq in cycles per output pixel, MTF); C fitted over [2 / L_in, 0.04] cycles per input pixel.

    The noise spectrum is that of `flat`, or `noise_psd` at the patch's own frequencies. Where noise subtraction leaves a
    negative power the MTF is negative too: clipping it to 0 would keep only the upward errors, so noise would read as detail."""
    f, pimg = radial_psd(patch)
    pnoise = radial_psd(flat)[1] if noise_psd is None else np.asarray(noise_psd)
    net = pimg - pnoise
    n = np.asarray(patch).shape[0]
    f_in = f * scale
    band = (f_in >= 2.0 / (n / scale) - 1e-12) & (f_in <= FIT_MAX) & (net > 0)
    if not band.any():
        raise ValueError("no bins with signal above the noise in the fit band")
    c = math.exp(float(np.mean(np.log(net[band]) + beta * np.log(f[band]))))
    return f, np.sign(net) * np.sqrt(np.abs(net) / (c * f ** (-beta)))


def acutance(freq: np.ndarray, mtf: np.ndarray, ppd: float) -> float:
    w = csf(np.asarray(freq, dtype=np.float64) * ppd)
    return float(np.sum(np.asarray(mtf) * w) / np.sum(w))


def render_dead_leaves(size: int, r_min: float, r_max: float, values=(0.1, 0.7), seed: int = 5) -> np.ndarray:
    """Disks drawn in order, later on top; radius density r^-3 on [r_min, r_max]; drawn until every pixel is covered."""
    rng = np.random.default_rng(seed)
    img = np.full((size, size), np.nan)
    a, b = r_min**-2.0, r_max**-2.0
    batch = 4096
    drawn = 0
    uncovered = size * size
    while uncovered > 0:
        step = batch if uncovered > 1000 else 200
        r = (a - rng.random(step) * (a - b)) ** -0.5
        cx = rng.random(step) * size
        cy = rng.random(step) * size
        val = rng.choice(np.asarray(values, dtype=np.float64), step)
        for i in range(step):
            x0, x1 = max(0, int(math.ceil(cx[i] - r[i]))), min(size - 1, int(math.floor(cx[i] + r[i])))
            y0, y1 = max(0, int(math.ceil(cy[i] - r[i]))), min(size - 1, int(math.floor(cy[i] + r[i])))
            if x0 > x1 or y0 > y1:
                continue
            xs = np.arange(x0, x1 + 1) - cx[i]
            ys = (np.arange(y0, y1 + 1) - cy[i])[:, None]
            img[y0:y1 + 1, x0:x1 + 1][ys * ys + xs * xs <= r[i] * r[i]] = val[i]
        drawn += step
        uncovered = int(np.isnan(img).sum())
    return img

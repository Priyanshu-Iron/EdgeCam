"""Full-resolution detail check (spec 4.2): is a full-resolution RAW frame real detail, or upscaled binned data?"""
import math

import numpy as np
from PIL import Image

CROP = 1024
RATIO_WORKS = 2.0
COHERENCE_MIN = 0.1       # full pair must also be coherent in the band, so noise alone cannot pass on a lucky ratio
QUAD_CORRELATION = 0.3
TOLERANCE = 0.02
GREEN_PLANES = {"RGGB": 1, "GRBG": 0, "GBRG": 0, "BGGR": 1}  # first green in planes() order (0,0), (0,1), (1,0), (1,1)


def _tile_means(frame: np.ndarray) -> np.ndarray:
    f = np.asarray(frame, dtype=np.float64)
    h, w = (f.shape[0] // 4) * 4, (f.shape[1] // 4) * 4
    return f[:h, :w].reshape(h // 4, 4, w // 4, 4).mean(axis=(0, 2))


def mosaic_kind(frame: np.ndarray) -> str:
    """"bayer" if the 16 per-position means of the 4x4 tile repeat with period 2 within 2%; "quad_bayer" if each 2x2 block of the tile is uniform within 2%."""
    m = _tile_means(frame)
    tol = TOLERANCE * float(np.abs(m).max())
    if np.abs(m[:2] - m[2:]).max() <= tol and np.abs(m[:, :2] - m[:, 2:]).max() <= tol:
        return "bayer"
    blocks = m.reshape(2, 2, 2, 2)  # block row, row in block, block column, column in block
    if (blocks.max(axis=(1, 3)) - blocks.min(axis=(1, 3))).max() <= tol:
        return "quad_bayer"
    return "unknown"


def _spectra(a: np.ndarray, b: np.ndarray, lo: float, hi: float):
    a = np.asarray(a, dtype=np.float64)
    b = np.asarray(b, dtype=np.float64)
    h, w = a.shape
    window = np.hanning(h)[:, None] * np.hanning(w)[None, :]
    fa = np.fft.fft2((a - a.mean()) * window)
    fb = np.fft.fft2((b - b.mean()) * window)
    radius = np.hypot(np.fft.fftfreq(h)[:, None], np.fft.fftfreq(w)[None, :])
    return fa, fb, (radius >= lo) & (radius <= hi)


def band_copower(a: np.ndarray, b: np.ndarray, lo: float = 0.25, hi: float = 0.5) -> float:
    """Sum of Re(A x conj(B)) over radial frequencies lo..hi cycles per sample, Hann-windowed, mean removed."""
    fa, fb, mask = _spectra(a, b, lo, hi)
    return float((fa * np.conj(fb)).real[mask].sum())


def upscale2x(plane: np.ndarray) -> np.ndarray:
    """Bicubic 2x upscale."""
    p = np.asarray(plane, dtype=np.float32)
    return np.asarray(Image.fromarray(p, mode="F").resize((p.shape[1] * 2, p.shape[0] * 2), Image.BICUBIC), dtype=np.float64)


def _centre(plane: np.ndarray, size: int) -> np.ndarray:
    h, w = plane.shape
    y, x = (h - size) // 2, (w - size) // 2
    return plane[y:y + size, x:x + size]


def _coherence(a: np.ndarray, b: np.ndarray) -> float:
    fa, fb, mask = _spectra(a, b, 0.25, 0.5)
    denom = math.sqrt(float((np.abs(fa[mask]) ** 2).sum()) * float((np.abs(fb[mask]) ** 2).sum()))
    return float((fa * np.conj(fb)).real[mask].sum()) / denom if denom > 0 else 0.0


def _quad_difference(frame: np.ndarray) -> np.ndarray:
    f = np.asarray(frame, dtype=np.float64)
    h, w = (f.shape[0] // 2) * 2, (f.shape[1] // 2) * 2
    return f[0:h:2, 0:w:2] - f[1:h:2, 1:w:2]  # p00 - p11 in every 2x2 block (blocks are same-colour in a quad mosaic)


def _correlation(x: np.ndarray, y: np.ndarray) -> float:
    x, y = x.ravel() - x.mean(), y.ravel() - y.mean()
    denom = math.sqrt(float((x * x).sum()) * float((y * y).sum()))
    return float((x * y).sum()) / denom if denom > 0 else 0.0


def detail_verdict(full_a, full_b, binned_a, binned_b, cfa: str = "RGGB") -> tuple:
    kind = mosaic_kind(full_a)
    if kind == "bayer":
        index = GREEN_PLANES.get(cfa, 1)
        r, c = divmod(index, 2)

        def green(f):
            return np.asarray(f, dtype=np.float64)[r::2, c::2]

        fa, fb = green(full_a), green(full_b)
        ua, ub = upscale2x(green(binned_a)), upscale2x(green(binned_b))
        size = min(CROP, *fa.shape, *ua.shape)
        fa, fb, ua, ub = (_centre(p, size) for p in (fa, fb, ua, ub))
        full_power = band_copower(fa, fb)
        ratio = full_power / max(band_copower(ua, ub), 1e-12)
        coherence = _coherence(fa, fb)
        works = ratio > RATIO_WORKS and coherence > COHERENCE_MIN
        return ("works" if works else "does_not_work"), {"mosaic": kind, "ratio": ratio, "fullBandCoherence": coherence}
    if kind == "quad_bayer":
        correlation = _correlation(_quad_difference(full_a), _quad_difference(full_b))
        return ("works" if correlation > QUAD_CORRELATION else "does_not_work"), {"mosaic": kind, "correlation": correlation}
    return "inconclusive", {"mosaic": kind}

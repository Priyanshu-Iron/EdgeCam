"""Finding the same object-space region in every app's picture (M7 spec 6.2, 6.4, 6.5).

Pixel positions have pixel centres at integers. Region bounds from common_region are pixel edges, usable as slices.
"""
import math
from dataclasses import dataclass

import numpy as np

from . import bench_charts, chart
from .resample import bilinear

LOCATE_MAX_SIDE = 2000
SQUARE_DISC_MM, SURROUND_DISC_MM, SURROUND_OFFSET_MM, SQUARE_RATIO = 10.0, 4.0, 32.5, 0.7
WEDGE_DISC_MM, WEDGE_RATIO = 10.0, 0.5

SIMILAR_SIDE = 1024
LOG_OFFSET = 0.01
SCALE_RANGE, SCALE_STEP = (0.80, 1.25), 1.005
FINE_STEP, FINE_REACH = 0.001, 0.01
CANDIDATES = 3
MIN_PEAK = 0.05
REGION_MARGIN = 0.02


@dataclass
class ChartFit:
    affine: np.ndarray  # 2x3, chart mm -> full-resolution image px
    px_per_mm: float    # sqrt(|det A[:, :2]|)
    residual_px: float  # RMS distance of the four fiducials from the fit
    rotation: int       # degrees counterclockwise the chart appears turned: 90 for np.rot90(upright, 1)


def downsample_box(y: np.ndarray, max_side: int) -> tuple[np.ndarray, int]:
    """(box means, integer factor) with the long side at most max_side; incomplete blocks at the right and bottom are dropped.
    Small pixel p covers full pixels f p to f p + f - 1, so its centre is at f p + (f - 1) / 2."""
    return _box(y, max(1, math.ceil(max(y.shape) / max_side)))


def _box(y: np.ndarray, f: int) -> tuple[np.ndarray, int]:
    if f == 1:
        return np.asarray(y), 1
    h, w = y.shape[0] // f, y.shape[1] // f
    return y[:h * f, :w * f].reshape(h, f, w, f).mean(axis=(1, 3)), f


def map_mm(fit: ChartFit, points_mm: np.ndarray) -> np.ndarray:
    return np.asarray(points_mm, dtype=np.float64) @ fit.affine[:, :2].T + fit.affine[:, 2]


def scale_along(fit: ChartFit, normal_mm: tuple[float, float]) -> float:
    """Pixels per mm along a unit direction of the chart."""
    return float(np.linalg.norm(fit.affine[:, :2] @ np.asarray(normal_mm, dtype=np.float64)))


def _disc_mean(y: np.ndarray, affine: np.ndarray, centre_mm, diameter_mm: float) -> float:
    """Mean of y over a disc on the chart; NaN when part of it is outside the image."""
    g = (np.arange(15) + 0.5) / 15 - 0.5
    dx, dy = np.meshgrid(g * diameter_mm, g * diameter_mm)
    inside = np.hypot(dx, dy) <= diameter_mm / 2
    p = np.column_stack([centre_mm[0] + dx[inside], centre_mm[1] + dy[inside]]) @ affine[:, :2].T + affine[:, 2]
    return float(bilinear(y, p[:, 0], p[:, 1], np.nan).mean())


def _chart_upright(y: np.ndarray, affine: np.ndarray) -> bool:
    d = SURROUND_OFFSET_MM
    for cx, cy in chart.SQUARES_MM:
        around = np.mean([_disc_mean(y, affine, (cx + i, cy + j), SURROUND_DISC_MM) for i, j in ((d, 0), (-d, 0), (0, d), (0, -d))])
        if not _disc_mean(y, affine, (cx, cy), SQUARE_DISC_MM) < SQUARE_RATIO * around:
            return False
    return True


def _wedge_upright(y: np.ndarray, affine: np.ndarray) -> bool:
    paper = _disc_mean(y, affine, bench_charts.PAPER_PROBE_MM, WEDGE_DISC_MM)
    return _disc_mean(y, affine, bench_charts.ORIENTATION_DISC_MM[0], WEDGE_DISC_MM) < WEDGE_RATIO * paper


def _locate(y: np.ndarray, fiducials, upright) -> ChartFit | None:
    """Fit in y's own pixels. fiducials: image positions of the sheet's corners as they lie in the image (top left, top right,
    bottom left, bottom right); exactly one way of turning the sheet must pass `upright`."""
    if fiducials is None:
        fiducials = chart.find_fiducials(y)
        if fiducials is None:
            return None
    p = np.asarray(fiducials, dtype=np.float64)
    ring_px, ring_mm = p[[0, 1, 3, 2]], np.array(chart.FIDUCIALS_MM)[[0, 1, 3, 2]]
    found = []
    for k in range(4):
        mm = np.roll(ring_mm, -k, axis=0)  # turned counterclockwise by 90 k degrees, sheet corner k is at the image's top left
        affine = chart.fit_affine(mm, ring_px)
        if upright(y, affine):
            residual = mm @ affine[:, :2].T + affine[:, 2] - ring_px
            found.append(ChartFit(affine, math.sqrt(abs(np.linalg.det(affine[:, :2]))), float(np.sqrt((residual**2).sum(axis=1).mean())), 90 * k))
    return found[0] if len(found) == 1 else None


def _to_full(fit: ChartFit, f: int, x_offset: int = 0) -> ChartFit:
    affine = fit.affine * f
    affine[:, 2] += (f - 1) / 2
    affine[0, 2] += x_offset * f
    return ChartFit(affine, fit.px_per_mm * f, fit.residual_px * f, fit.rotation)


def _to_small(points, f: int):
    return None if points is None else (np.asarray(points, dtype=np.float64) - (f - 1) / 2) / f


def locate_chart(y: np.ndarray, fiducials=None) -> ChartFit | None:
    """The resolution chart at any of the four right-angle orientations, or None when it is not found or its orientation is not
    verified. fiducials given by hand (full-resolution px, in the order they lie in the image) skip only the detection."""
    small, f = downsample_box(y, LOCATE_MAX_SIDE)
    fit = _locate(small, _to_small(fiducials, f), _chart_upright)
    return None if fit is None else _to_full(fit, f)


def locate_wedge_sheets(y: np.ndarray, fiducials=None) -> tuple[ChartFit, ChartFit] | None:
    """(left, right) wedge sheets, one in each half of the image. fiducials: the left sheet's four, then the right one's."""
    small, f = downsample_box(y, LOCATE_MAX_SIDE)
    middle = small.shape[1] // 2
    by_hand = _to_small(fiducials, f)
    fits = []
    for i, x0 in enumerate((0, middle)):
        half = small[:, :middle] if i == 0 else small[:, middle:]
        points = None if by_hand is None else by_hand[4 * i:4 * i + 4] - [x0, 0]
        fit = _locate(half, points, _wedge_upright)
        if fit is None:
            return None
        fits.append(_to_full(fit, f, x0))
    return fits[0], fits[1]


@dataclass
class SimilarFit:
    """image px = scale * reference px + (tx, ty), both at full resolution. With rotated180 the image px are those of the image
    after turning it by 180 degrees."""
    scale: float
    tx: float
    ty: float
    rotated180: bool
    peak: float  # phase correlation peak; 1 for identical images


def _parabola(left: float, centre: float, right: float) -> float:
    d = left - 2 * centre + right
    return 0.0 if d >= 0 else float(np.clip(0.5 * (left - right) / d, -0.5, 0.5))


class _Correlator:
    """Phase correlation of a reference against an image sampled on the reference grid."""

    def __init__(self, ref: np.ndarray):
        h, w = ref.shape
        self.window = np.outer(np.hanning(h + 2)[1:-1], np.hanning(w + 2)[1:-1]).astype(np.float32)
        self.shape = ref.shape
        self.spectrum = np.conj(self._fft(ref))
        self.y, self.x = np.arange(h, dtype=np.float64), np.arange(w, dtype=np.float64)

    def _fft(self, a):
        return np.fft.rfft2((a - a.mean()) * self.window)

    def __call__(self, img: np.ndarray, s: float, t) -> tuple[float, float, float]:
        """(peak, dx, dy): what is at r in the reference is at s (r + d) + t in the image."""
        xs, ys = s * self.x + t[0], s * self.y + t[1]
        ix, iy = (xs >= 0) & (xs <= img.shape[1] - 1), (ys >= 0) & (ys <= img.shape[0] - 1)
        if ix.sum() < 16 or iy.sum() < 16:
            return 0.0, 0.0, 0.0
        sampled = _sample_grid(img, xs[ix], ys[iy])
        a = np.full(self.shape, sampled.mean(), dtype=np.float32)
        a[np.ix_(iy, ix)] = sampled
        cross = self._fft(a) * self.spectrum
        magnitude = np.abs(cross)
        corr = np.fft.irfft2(cross / np.maximum(magnitude, 1e-12 * magnitude.max() + 1e-300), s=self.shape)
        h, w = self.shape
        py, px = np.unravel_index(int(np.argmax(corr)), corr.shape)
        dx = px + _parabola(corr[py, px - 1], corr[py, px], corr[py, (px + 1) % w])
        dy = py + _parabola(corr[py - 1, px], corr[py, px], corr[(py + 1) % h, px])
        return float(corr[py, px]), dx - w if dx > w / 2 else dx, dy - h if dy > h / 2 else dy


def _sample_grid(img: np.ndarray, xs: np.ndarray, ys: np.ndarray) -> np.ndarray:
    """Bilinear samples on the grid ys x xs, one axis at a time; positions must lie inside the image."""
    x0 = np.minimum(xs.astype(np.int64), img.shape[1] - 2)
    y0 = np.minimum(ys.astype(np.int64), img.shape[0] - 2)
    tx, ty = (xs - x0).astype(np.float32), (ys - y0).astype(np.float32)[:, None]
    rows = img[y0] * (1 - ty) + img[y0 + 1] * ty
    return rows[:, x0] * (1 - tx) + rows[:, x0 + 1] * tx


def _prepared(y: np.ndarray, f: int) -> np.ndarray:
    return np.log(_box(y, f)[0] + LOG_OFFSET).astype(np.float32)


def _halved(log_image: np.ndarray) -> np.ndarray:
    return _box(log_image, 2)[0]


def fit_similar(ref_y: np.ndarray, y: np.ndarray) -> SimilarFit | None:
    """Scale and shift between two pictures from one viewpoint; None when they share no view. Every scale of the grid is tried at
    half the working resolution, then the best few are refined at the full working resolution of about 1024 px."""
    f_ref, f_img = (max(1, round(max(a.shape) / SIMILAR_SIDE)) for a in (ref_y, y))
    ref = _prepared(ref_y, f_ref)
    images = {turned: _prepared(y[::-1, ::-1] if turned else y, f_img) for turned in (False, True)}
    coarse, coarse_images = _Correlator(_halved(ref)), {k: _halved(v) for k, v in images.items()}
    scales = SCALE_RANGE[0] * SCALE_STEP ** np.arange(math.floor(math.log(SCALE_RANGE[1] / SCALE_RANGE[0]) / math.log(SCALE_STEP)) + 1)
    trials = []
    for turned, img in coarse_images.items():
        for s in scales:
            peak, dx, dy = coarse(img, s, (0.0, 0.0))
            trials.append((peak, s, s * dx, s * dy, turned))
    trials.sort(key=lambda t: -t[0])
    fine = _Correlator(ref)
    centre = np.array([ref.shape[1] - 1, ref.shape[0] - 1]) / 2
    best = None
    for _, s0, tx, ty, turned in trials[:CANDIDATES]:
        # Coarse pixel p is centred on working pixel 2 p + 0.5, on both sides.
        t = 2 * np.array([tx, ty]) + 0.5 - 0.5 * s0
        middle = s0 * centre + t  # stays put while the scale varies, so only the scale error is left to see
        curve = []
        for k in range(-round(FINE_REACH / FINE_STEP), round(FINE_REACH / FINE_STEP) + 1):
            s = s0 * (1 + FINE_STEP * k)
            curve.append((fine(images[turned], s, middle - s * centre)[0], s))
        i = int(np.argmax([c[0] for c in curve]))
        s = curve[i][1]
        if 0 < i < len(curve) - 1:
            s += s0 * FINE_STEP * _parabola(curve[i - 1][0], curve[i][0], curve[i + 1][0])
        t = middle - s * centre
        for _ in range(3):  # each pass samples the image closer to the reference
            peak, dx, dy = fine(images[turned], s, t)
            t = t + s * np.array([dx, dy])
            if max(abs(dx), abs(dy)) < 0.02:
                break
        if best is None or peak > best[0]:
            best = (peak, s, t, turned)
    peak, s, t, turned = best
    if peak < MIN_PEAK:
        return None
    # Working pixel p is centred on full pixel f p + (f - 1) / 2.
    scale = s * f_img / f_ref
    tx, ty = f_img * t + (f_img - 1) / 2 - scale * (f_ref - 1) / 2
    return SimilarFit(float(scale), float(tx), float(ty), turned, float(peak))


def common_region(ref_shape: tuple[int, int], images: list[tuple[tuple[int, int], SimilarFit]]) -> tuple[int, int, int, int]:
    """(x0, y0, x1, y1) in reference px that every picture shows, less 2% of its size on each side. Shapes are (height, width)."""
    x0, y0, x1, y1 = 0.0, 0.0, float(ref_shape[1]), float(ref_shape[0])
    for (h, w), fit in images:
        x0, x1 = max(x0, -fit.tx / fit.scale), min(x1, (w - fit.tx) / fit.scale)
        y0, y1 = max(y0, -fit.ty / fit.scale), min(y1, (h - fit.ty) / fit.scale)
    if x1 <= x0 or y1 <= y0:
        raise ValueError("the pictures do not overlap")
    mx, my = REGION_MARGIN * (x1 - x0), REGION_MARGIN * (y1 - y0)
    return math.ceil(x0 + mx - 1e-6), math.ceil(y0 + my - 1e-6), math.floor(x1 - mx + 1e-6), math.floor(y1 - my + 1e-6)

"""The printable A4 resolution chart and how to find it in an image (M5 spec 11.1, 11.2).

Chart positions are in mm from the sheet's top left corner. Image positions have pixel centres at integer coordinates,
so the chart point X mm sits at X * dpi / 25.4 - 0.5 in the rendered chart.
"""
import functools
import itertools
import math

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from .acutance import fit_beta, render_dead_leaves
from .components import label
from .sfr import srgb_to_linear

CHART_MM = (297.0, 210.0)
FIDUCIALS_MM = [(12.0, 12.0), (285.0, 12.0), (12.0, 198.0), (285.0, 198.0)]
FIDUCIAL_SIDE_MM = 12.0
SQUARES_MM = [(62.0, 62.0), (62.0, 148.0)]
SQUARE_SIDE_MM, SQUARE_ANGLE_DEG, SURROUND_SIDE_MM = 50.0, 5.0, 80.0
SQUARE_CODE, SURROUND_CODE = 100, 200
DEAD_LEAVES_MM = (172.0, 105.0, 100.0)  # centre and side
DEAD_LEAVES_RADII_MM = (0.2, 25.0)
FLATS_MM = [(257.0, 40.0), (257.0, 170.0)]
FLAT_SIDE_MM, FLAT_CODE = 30.0, 130
STAR_MM = (257.0, 105.0, 60.0, 72)  # centre, diameter, spokes
LABEL = "EdgeCam SR chart v1 - print at 100% on A4"

DOWNSAMPLE = 4
SMALL_IMAGE_PX = 1024  # images up to this long side are searched again at half the downsampling if nothing is found
DARK_FRACTION = 0.4
MIN_COMPONENT_PX = 20
MAX_CANDIDATES = 12
ASPECT = (FIDUCIALS_MM[1][0] - FIDUCIALS_MM[0][0]) / (FIDUCIALS_MM[2][1] - FIDUCIALS_MM[0][1])  # 273:186
ASPECT_TOLERANCE = 0.10
MAX_SHAPE_ERROR = 0.05  # RMS corner error of the best rectangle, as a fraction of the diagonal


def sheet_shape(dpi: int) -> tuple[int, int]:
    return round(CHART_MM[1] * dpi / 25.4), round(CHART_MM[0] * dpi / 25.4)


def _grid(shape, cx, cy, radius):
    """Row and column slices around (cx, cy) px and the offsets of their pixel centres from it."""
    y0, y1 = max(0, math.floor(cy - radius)), min(shape[0], math.ceil(cy + radius) + 2)
    x0, x1 = max(0, math.floor(cx - radius)), min(shape[1], math.ceil(cx + radius) + 2)
    return (slice(y0, y1), slice(x0, x1)), np.arange(x0, x1) - cx, (np.arange(y0, y1) - cy)[:, None]


def _paint(img, where, coverage, value):
    img[where] = img[where] * (1 - coverage) + value * coverage


def draw_square(img: np.ndarray, dpi: int, cx_mm: float, cy_mm: float, side_mm: float, value: float, angle_deg: float = 0.0) -> None:
    """Paint a square with edges antialiased over one pixel."""
    s = dpi / 25.4
    cx, cy, half = cx_mm * s - 0.5, cy_mm * s - 0.5, side_mm * s / 2
    where, dx, dy = _grid(img.shape, cx, cy, half * 1.5)
    c, n = math.cos(math.radians(angle_deg)), math.sin(math.radians(angle_deg))
    u, v = dx * c + dy * n, dy * c - dx * n
    _paint(img, where, np.clip(half - np.maximum(np.abs(u), np.abs(v)) + 0.5, 0, 1), value)


def draw_disc(img: np.ndarray, dpi: int, cx_mm: float, cy_mm: float, diameter_mm: float, value: float) -> None:
    s = dpi / 25.4
    where, dx, dy = _grid(img.shape, cx_mm * s - 0.5, cy_mm * s - 0.5, diameter_mm * s / 2 + 1)
    _paint(img, where, np.clip(diameter_mm * s / 2 - np.hypot(dx, dy) + 0.5, 0, 1), value)


def draw_label(img: np.ndarray, dpi: int, text: str, cy_mm: float = 203.0) -> np.ndarray:
    """The image as uint8 with `text` centred near the bottom edge."""
    pil = Image.fromarray(np.rint(img).astype(np.uint8))
    draw = ImageDraw.Draw(pil)
    draw.text((CHART_MM[0] / 2 * dpi / 25.4, cy_mm * dpi / 25.4), text, fill=0, font=ImageFont.load_default(max(8, dpi // 8)), anchor="mm")
    return np.array(pil)


def draw_fiducials(img: np.ndarray, dpi: int) -> None:
    for x, y in FIDUCIALS_MM:
        draw_square(img, dpi, x, y, FIDUCIAL_SIDE_MM, 0)


def _dead_leaves(dpi: int) -> np.ndarray:
    s = dpi / 25.4
    side = round(DEAD_LEAVES_MM[2] * s)
    return render_dead_leaves(side, DEAD_LEAVES_RADII_MM[0] * s, DEAD_LEAVES_RADII_MM[1] * s, values=np.arange(50, 211), seed=5)


@functools.lru_cache(maxsize=2)
def _render(dpi: int) -> np.ndarray:
    img = np.full(sheet_shape(dpi), 255.0)
    s = dpi / 25.4
    draw_fiducials(img, dpi)
    for x, y in SQUARES_MM:
        draw_square(img, dpi, x, y, SURROUND_SIDE_MM, SURROUND_CODE)
        draw_square(img, dpi, x, y, SQUARE_SIDE_MM, SQUARE_CODE, SQUARE_ANGLE_DEG)
    leaves = _dead_leaves(dpi)
    x0, y0 = round(DEAD_LEAVES_MM[0] * s - leaves.shape[1] / 2), round(DEAD_LEAVES_MM[1] * s - leaves.shape[0] / 2)
    img[y0:y0 + leaves.shape[0], x0:x0 + leaves.shape[1]] = leaves
    for x, y in FLATS_MM:
        draw_square(img, dpi, x, y, FLAT_SIDE_MM, FLAT_CODE)
    cx, cy, diameter, spokes = STAR_MM
    where, dx, dy = _grid(img.shape, cx * s - 0.5, cy * s - 0.5, diameter * s / 2)
    r = np.hypot(dx, dy)
    spoke = 0.5 + 0.5 * np.clip(np.sin(spokes * np.arctan2(dy, dx)) * np.maximum(r, 1e-9) * 2 / spokes, -1, 1)
    _paint(img, where, spoke * (r <= diameter * s / 2), 0)
    out = draw_label(img, dpi, LABEL)
    out.flags.writeable = False
    return out


def render_chart(dpi: int = 300) -> np.ndarray:
    """uint8 sRGB grey, A4 landscape."""
    return _render(dpi).copy()


@functools.lru_cache(maxsize=1)
def chart_beta() -> float:
    """Spectral slope of the dead-leaves patch at 300 dpi, on linear values because the texture MTF is measured on linear luminance."""
    return fit_beta(srgb_to_linear(_dead_leaves(300)))


def chart_rois_mm() -> dict:
    """(cx, cy, w, h) in mm: "edgesV" and "edgesH" (4 each), "deadLeaves", "flat" (2)."""
    a, half = math.radians(SQUARE_ANGLE_DEG), SQUARE_SIDE_MM / 2
    c, s = half * math.cos(a), half * math.sin(a)
    vertical, horizontal = [], []
    for x, y in SQUARES_MM:
        vertical += [(x - c, y - s, 16.0, 30.0), (x + c, y + s, 16.0, 30.0)]
        horizontal += [(x + s, y - c, 30.0, 16.0), (x - s, y + c, 30.0, 16.0)]
    return {"edgesV": vertical, "edgesH": horizontal, "deadLeaves": (DEAD_LEAVES_MM[0], DEAD_LEAVES_MM[1], 80.0, 80.0),
            "flat": [(x, y, 20.0, 20.0) for x, y in FLATS_MM]}


def _box_down(y: np.ndarray, f: int) -> np.ndarray:
    h, w = y.shape[0] // f * f, y.shape[1] // f * f
    return y[:h, :w].reshape(h // f, f, w // f, f).mean(axis=(1, 3))


def _refine(y: np.ndarray, box: tuple[int, int, int, int]) -> tuple[float, float]:
    """Centroid of the pixels darker than halfway between the square and its border inside `box` (x0, y0, x1, y1)."""
    x0, y0, x1, y1 = box
    p = y[y0:y1, x0:x1]
    border = np.median(np.concatenate([p[0], p[-1], p[:, 0], p[:, -1]]))
    dark = np.median(p[p.shape[0] // 4:-(p.shape[0] // 4), p.shape[1] // 4:-(p.shape[1] // 4)])
    yy, xx = np.nonzero(p < 0.5 * (border + dark))
    return float(x0 + xx.mean()), float(y0 + yy.mean())


def _rectangle_error(ring: np.ndarray) -> float | None:
    """RMS corner error of the 273:186 rectangle (either way round) on four corners in ring order, over its diagonal."""
    a = (np.linalg.norm(ring[1] - ring[0]) + np.linalg.norm(ring[2] - ring[3])) / 2
    b = (np.linalg.norm(ring[2] - ring[1]) + np.linalg.norm(ring[3] - ring[0])) / 2
    if min(a, b) <= 0 or abs(max(a, b) / min(a, b) / ASPECT - 1) > ASPECT_TOLERANCE:
        return None
    w, h = (ASPECT, 1.0) if a >= b else (1.0, ASPECT)
    model = np.array([0, w, w + 1j * h, 1j * h]) - (w + 1j * h) / 2
    points = ring[:, 0] + 1j * ring[:, 1]
    points = points - points.mean()
    scale = np.vdot(model, points) / np.vdot(model, model)  # least-squares rotation and scale
    return float(np.sqrt(np.mean(np.abs(points - scale * model) ** 2)) / (abs(scale) * math.hypot(w, h)))


def _search(y: np.ndarray, factor: int) -> list[tuple[float, float]] | None:
    small = _box_down(y, factor)
    if small.size == 0:
        return None
    labels, n = label(small < DARK_FRACTION * np.percentile(small, 90))
    if n < 4:
        return None
    area = np.bincount(labels.ravel(), minlength=n + 1)
    yy, xx = np.nonzero(labels)
    lab = labels[yy, xx]
    lo_x, hi_x = np.full(n + 1, small.shape[1]), np.full(n + 1, -1)
    lo_y, hi_y = np.full(n + 1, small.shape[0]), np.full(n + 1, -1)
    np.minimum.at(lo_x, lab, xx), np.maximum.at(hi_x, lab, xx)
    np.minimum.at(lo_y, lab, yy), np.maximum.at(hi_y, lab, yy)
    found = []
    for i in range(1, n + 1):
        w, h = hi_x[i] - lo_x[i] + 1, hi_y[i] - lo_y[i] + 1
        if area[i] >= MIN_COMPONENT_PX and 0.7 <= w / h <= 1.4 and area[i] >= 0.75 * w * h:
            found.append((int(area[i]), int(lo_x[i]), int(lo_y[i]), int(hi_x[i]), int(hi_y[i])))
    found = sorted(found, reverse=True)[:MAX_CANDIDATES]
    centres = np.array([((a + c) / 2, (b + d) / 2) for _, a, b, c, d in found])
    best = None
    for four in itertools.combinations(range(len(found)), 4):
        areas = np.array([found[i][0] for i in four], dtype=float)
        if areas.max() > 2 * np.median(areas) or areas.min() < 0.5 * np.median(areas):
            continue
        p = centres[list(four)]
        order = np.argsort(np.arctan2(*(p - p.mean(axis=0)).T[::-1]))  # clockwise on screen (y points down)
        order = np.roll(order, -int(np.argmin(p[order].sum(axis=1))))  # from the top left corner
        error = _rectangle_error(p[order])
        if error is not None and error < MAX_SHAPE_ERROR and (best is None or error < best[0]):
            best = (error, [four[i] for i in order])
    if best is None:
        return None
    ring = []
    for i in best[1]:
        _, a, b, c, d = found[i]
        ring.append(_refine(y, (max(0, (a - 1) * factor), max(0, (b - 1) * factor),
                                min(y.shape[1], (c + 2) * factor), min(y.shape[0], (d + 2) * factor))))
    return [ring[0], ring[1], ring[3], ring[2]]


def find_fiducials(y: np.ndarray) -> list[tuple[float, float]] | None:
    """Centres of the four black squares in image px, or None: top left, top right, bottom left, bottom right as they lie in the
    image, which is FIDUCIALS_MM order for an upright chart (a chart turned by 90 degrees or more needs relabelling)."""
    y = np.asarray(y, dtype=np.float64)
    found = _search(y, DOWNSAMPLE)
    if found is None and max(y.shape) <= SMALL_IMAGE_PX:
        found = _search(y, DOWNSAMPLE // 2)
    return found


def fit_affine(src: list[tuple], dst: list[tuple]) -> np.ndarray:
    """The 2x3 matrix A with dst ~ A[:, :2] src + A[:, 2], by least squares."""
    s = np.asarray(src, dtype=np.float64)
    return np.linalg.lstsq(np.column_stack([s, np.ones(len(s))]), np.asarray(dst, dtype=np.float64), rcond=None)[0].T


def map_point(affine: np.ndarray, point, scale: float = 1.0, offset=(0.0, 0.0)) -> tuple[float, float]:
    """Chart mm -> px of an output `scale` times finer whose first pixel is `offset` (M5 spec 6.2)."""
    p = scale * (affine[:, :2] @ np.asarray(point, dtype=np.float64) + affine[:, 2]) + 0.5 * (scale - 1) - np.asarray(offset, dtype=float)
    return float(p[0]), float(p[1])


def map_rois(affine: np.ndarray, scale: float = 1.0, offset=(0.0, 0.0)) -> dict:
    """chart_rois_mm() as px boxes (x0, y0, x1, y1): the bounds of each region's mapped corners."""
    def box(roi):
        cx, cy, w, h = roi
        p = np.array([map_point(affine, (cx + i * w / 2, cy + j * h / 2), scale, offset) for i in (-1, 1) for j in (-1, 1)])
        return (*p.min(axis=0).tolist(), *p.max(axis=0).tolist())
    return {k: [box(r) for r in v] if isinstance(v, list) else box(v) for k, v in chart_rois_mm().items()}

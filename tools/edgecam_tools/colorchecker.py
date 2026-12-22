"""Finding a 24-patch ColorChecker and sampling its patches (M7 spec 6.3, 7). Written from the chart's own geometry: flat
squares on a 6 x 4 lattice whose last row is neutral.

Lattice coordinates are (column, row) in pitch units, patch 1 at (0, 0) and patch 24 at (5, 3). Image positions have pixel
centres at integers.
"""
import itertools
import math
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

from . import colour
from .bench_image import BenchImage
from .bench_register import downsample_box
from .components import label
from .resample import bilinear

DETECT_MAX_SIDE = 1500
STD_WINDOW, STD_FACTOR, STD_FLOOR = 5, 3.0, 0.004
CLIPPED_CODE, CRUSHED_CODE = 250 / 255, 2 / 255
MIN_COMPONENT_PX, MAX_AXIS_RATIO, MIN_SQUARENESS = 30, 1.6, 0.7
MAX_SEEDS, MIN_BASIS_ANGLE = 60, 60.0
INLIER_RADIUS, MIN_INLIERS = 0.25, 18
OUTLIER_FACTOR, OUTLIER_FLOOR, MIN_FIT_POINTS = 4.0, 0.01, 12
NEUTRAL_RATIO = 0.6
SAMPLE_SIDE, MIN_PATCH_PX = 0.4, 400
LATTICE = np.array([(c, r) for r in range(4) for c in range(6)], dtype=np.float64)
CORNERS = [0, 5, 18, 23]
NOT_FOUND, AMBIGUOUS = "ColorChecker not found", "ColorChecker orientation ambiguous"


class CheckerError(ValueError):
    pass


@dataclass
class CheckerFit:
    centres: np.ndarray     # (24, 2) full-resolution px, patch 1 to 24
    homography: np.ndarray  # 3x3, lattice -> image px
    pitch_px: float         # mean distance between neighbouring centres
    inliers: int            # patches located directly, 24 when the corners were given by hand
    manual: bool


@dataclass
class PatchStats:
    index: int          # 0-based
    n: int
    rgb: np.ndarray     # mean linear RGB
    y: float            # mean linear luminance
    sigma_y: float      # noise of the luminance after removing a plane
    clipped: bool       # a channel's encoded mean is at 250 of 255 or more
    crushed_code: bool  # no channel's encoded mean is above 2 of 255


def _project(h: np.ndarray, points: np.ndarray) -> np.ndarray:
    q = np.column_stack([points, np.ones(len(points))]) @ h.T
    return q[:, :2] / q[:, 2:]


def _homography(src: np.ndarray, dst: np.ndarray) -> np.ndarray:
    """Direct linear transform with Hartley's normalisation."""
    def normaliser(p):
        c = p.mean(axis=0)
        s = math.sqrt(2) / np.hypot(*(p - c).T).mean()
        return np.array([[s, 0, -s * c[0]], [0, s, -s * c[1]], [0, 0, 1.0]])

    ts, td = normaliser(src), normaliser(dst)
    (x, y), (u, v) = _project(ts, src).T, _project(td, dst).T
    one, zero = np.ones_like(x), np.zeros_like(x)
    a = np.vstack([np.column_stack([-x, -y, -one, zero, zero, zero, u * x, u * y, u]),
                   np.column_stack([zero, zero, zero, -x, -y, -one, v * x, v * y, v])])
    h = np.linalg.inv(td) @ np.linalg.svd(a)[2][-1].reshape(3, 3) @ ts
    return h / h[2, 2]


def _local_std(y: np.ndarray) -> np.ndarray:
    """Standard deviation in a 5x5 window, from summed-area tables; edge pixels are repeated outside the image."""
    r = STD_WINDOW // 2
    p = np.pad(y.astype(np.float64) - float(y.mean()), r, mode="edge")
    n = STD_WINDOW

    def box(a):
        s = np.pad(a, ((1, 0), (1, 0))).cumsum(axis=0).cumsum(axis=1)
        return (s[n:, n:] - s[:-n, n:] - s[n:, :-n] + s[:-n, :-n]) / (n * n)

    return np.sqrt(np.maximum(box(p * p) - box(p) ** 2, 0))


def _std_limits(std: np.ndarray) -> list[float]:
    """Spec 6.3's limit on the local deviation, then thirds of it down to the floor. On a strongly textured background the first
    one is so high that dark patches run into the chart's frame; the lower ones separate them."""
    limits = [max(STD_FACTOR * float(np.median(std)), STD_FLOOR)]
    while limits[-1] > STD_FLOOR:
        limits.append(max(limits[-1] / 3, STD_FLOOR))
    return limits


def _flat_squares(flat: np.ndarray) -> np.ndarray:
    """Centroids of the mask's roughly square components, largest first."""
    labels, n = label(flat)
    rows, cols = np.nonzero(labels)
    lab = labels[rows, cols]
    area = np.bincount(lab, minlength=n + 1).astype(np.float64)
    safe = np.maximum(area, 1)

    def mean(w):
        return np.bincount(lab, weights=w, minlength=n + 1) / safe

    mx, my = mean(cols), mean(rows)
    dx, dy = cols - mx[lab], rows - my[lab]
    xx, yy, xy = mean(dx * dx), mean(dy * dy), mean(dx * dy)
    half, spread = (xx + yy) / 2, np.hypot((xx - yy) / 2, xy)
    large, small = half + spread, np.maximum(half - spread, 1e-12)
    # A filled rectangle with sides a, b has second moments a^2 / 12 and b^2 / 12.
    keep = (area >= MIN_COMPONENT_PX) & (np.sqrt(large / small) <= MAX_AXIS_RATIO) & (area >= MIN_SQUARENESS * 12 * np.sqrt(large * small))
    keep = np.flatnonzero(keep)
    keep = keep[np.argsort(-area[keep], kind="stable")]
    return np.column_stack([mx[keep], my[keep]])


def _best_lattice(points: np.ndarray):
    """(lattice positions, image positions) of the inliers of the best 6 x 4 placement, up to a turn by 180 degrees; None if too few."""
    best = None
    for seed in points[:MAX_SEEDS]:
        distance = np.hypot(*(points - seed).T)
        around = np.argsort(distance, kind="stable")[1:5]
        for i, j in itertools.combinations(around, 2):
            u, v = points[i] - seed, points[j] - seed
            cross = u[0] * v[1] - u[1] * v[0]
            if cross < 0:
                u, v, cross = v, u, -cross
            angle = math.degrees(math.atan2(cross, u @ v))
            if not MIN_BASIS_ANGLE < angle < 180 - MIN_BASIS_ANGLE:
                continue
            basis = np.column_stack([u, v])
            cell = np.rint((points - seed) @ np.linalg.inv(basis).T).astype(int)
            error = np.hypot(*(points - seed - cell @ basis.T).T)
            near = (error <= INLIER_RADIUS * min(np.linalg.norm(u), np.linalg.norm(v))) & (np.abs(cell).max(axis=1) <= 5)
            grid = np.full((11, 11), -1)  # component at lattice offset (a, b) from the seed
            cost = np.full((11, 11), np.inf)
            for k in np.flatnonzero(near):
                a, b = cell[k] + 5
                if error[k] < cost[a, b]:
                    grid[a, b], cost[a, b] = k, error[k]
            for w, h in ((6, 4), (4, 6)):
                for a0 in range(5 - w + 1, 6):
                    for b0 in range(5 - h + 1, 6):
                        window = grid[a0:a0 + w, b0:b0 + h]
                        count = int((window >= 0).sum())
                        total = float(cost[a0:a0 + w, b0:b0 + h][window >= 0].sum())
                        if best is not None and (count, -total) <= (best[0], -best[1]):
                            continue
                        a, b = np.nonzero(window >= 0)
                        # Columns run along u, or along v with the rows against u, so that the lattice is never mirrored.
                        lattice = np.column_stack([a, b]) if w == 6 else np.column_stack([b, 3 - a])
                        best = (count, total, lattice.astype(np.float64), points[window[a, b]])
        if best is not None and best[0] == 24:
            break
    return None if best is None or best[0] < MIN_INLIERS else best[2:]


def _refit(points: np.ndarray, lattice: np.ndarray, image: np.ndarray):
    """Homography from the inliers, then once more from every component that agrees with it."""
    h = _homography(lattice, image)
    predicted = _project(h, LATTICE)
    distance = np.hypot(*(points[None] - predicted[:, None]).transpose(2, 0, 1))
    nearest = distance.argmin(axis=1)
    good = distance[np.arange(24), nearest] <= INLIER_RADIUS * _pitch(predicted)
    if good.sum() < MIN_INLIERS:
        return h, len(lattice)
    lattice, image = LATTICE[good], points[nearest[good]]
    # Noise can break a bright patch into pieces whose centroid is well off the patch's centre. Such a component still counts as
    # found, but is left out of the fit: the worst one is dropped while it stands out.
    while True:
        h = _homography(lattice, image)
        error = np.hypot(*(_project(h, lattice) - image).T)
        if len(lattice) <= MIN_FIT_POINTS or error.max() <= max(OUTLIER_FACTOR * float(np.median(error)), OUTLIER_FLOOR * _pitch(predicted)):
            return h, int(good.sum())
        keep = np.arange(len(lattice)) != error.argmax()
        lattice, image = lattice[keep], image[keep]


def _pitch(centres: np.ndarray) -> float:
    g = centres.reshape(4, 6, 2)
    return float(np.concatenate([np.linalg.norm(np.diff(g, axis=k), axis=2).ravel() for k in (0, 1)]).mean())


def _is_turned(lin_rgb: np.ndarray, h: np.ndarray) -> bool:
    """True when the lattice found is the chart turned by 180 degrees. Raises when the neutral row cannot be told."""
    means = np.array([lin_rgb[_inside(_quad(h, i, SAMPLE_SIDE), lin_rgb.shape)].mean(axis=0) for i in range(24)], dtype=np.float64)
    chroma = {}
    for row in (0, 3):
        rgb = means[6 * row:6 * row + 6]
        rgb = rgb / np.maximum(rgb.mean(axis=0), 1e-12)
        chroma[row] = float(((rgb.max(axis=1) - rgb.min(axis=1)) / np.maximum(rgb.max(axis=1), 1e-12)).mean())
    neutral = min(chroma, key=chroma.get)
    if not chroma[neutral] < NEUTRAL_RATIO * chroma[3 - neutral]:
        raise CheckerError(AMBIGUOUS)
    y = means[6 * neutral:6 * neutral + 6] @ colour.SRGB_TO_XYZ[1]
    step = np.diff(y)
    # The bright end must lie at column 0 of row 3, or at column 5 of row 0 when turned; anything else is no ColorChecker.
    if not (np.all(step < 0) if neutral == 3 else np.all(step > 0)):
        raise CheckerError(AMBIGUOUS)
    return neutral == 0


def _fit(h: np.ndarray, inliers: int, manual: bool) -> CheckerFit:
    centres = _project(h, LATTICE)
    return CheckerFit(centres, h, _pitch(centres), inliers, manual)


def detect(img: BenchImage, corners=None) -> CheckerFit:
    """corners: centres of patches 1, 6, 19 and 24 in the upright image, given by hand; they skip the search."""
    if corners is not None:
        return _fit(_homography(LATTICE[CORNERS], np.asarray(corners, dtype=np.float64).reshape(4, 2)), 24, True)
    linear = colour.srgb_decode(img.rgb)
    small, f = _shrink(linear)
    y = small @ colour.RGB_TO_XYZ[img.space][1].astype(small.dtype)
    std, usable = _local_std(y), small.max(axis=2) < colour.srgb_decode(CLIPPED_CODE)
    h, inliers = None, 0
    for limit in _std_limits(std):
        points = _flat_squares((std < limit) & usable)
        found = _best_lattice(points) if len(points) >= MIN_INLIERS else None
        if found is not None:
            candidate, count = _refit(points, *found)
            if count > inliers:
                h, inliers = candidate, count
        if inliers == 24:
            break
    if h is None:
        raise CheckerError(NOT_FOUND)
    if _is_turned(small, h):
        h = h @ np.array([[-1.0, 0, 5], [0, -1.0, 3], [0, 0, 1]])
        h = h / h[2, 2]
    to_full = np.array([[f, 0, (f - 1) / 2], [0, f, (f - 1) / 2], [0, 0, 1.0]])
    return _fit(to_full @ h, inliers, False)


def _shrink(rgb: np.ndarray) -> tuple[np.ndarray, int]:
    planes = [downsample_box(rgb[..., c], DETECT_MAX_SIDE) for c in range(3)]
    return np.stack([p for p, _ in planes], axis=2), planes[0][1]


def _quad(h: np.ndarray, index: int, side: float) -> np.ndarray:
    return _project(h, LATTICE[index] + side / 2 * np.array([(-1, -1), (1, -1), (1, 1), (-1, 1)]))


def patch_region(fit: CheckerFit, index: int, side_pitch: float = SAMPLE_SIDE) -> np.ndarray:
    """Corners of the square of side `side_pitch` pitches at the centre of patch `index` (0-based), in image px."""
    return _quad(fit.homography, index, side_pitch)


def _inside(quad: np.ndarray, shape) -> tuple[np.ndarray, np.ndarray]:
    """(rows, columns) of the pixels whose centres lie in a convex quad."""
    x0, y0 = np.maximum(np.floor(quad.min(axis=0)), 0).astype(int)
    x1, y1 = np.minimum(np.ceil(quad.max(axis=0)), [shape[1] - 1, shape[0] - 1]).astype(int)
    if x1 < x0 or y1 < y0:
        return np.empty(0, int), np.empty(0, int)
    yy, xx = np.mgrid[y0:y1 + 1, x0:x1 + 1]
    sides = np.array([(b[0] - a[0]) * (yy - a[1]) - (b[1] - a[1]) * (xx - a[0]) for a, b in zip(quad, np.roll(quad, -1, axis=0))])
    inside = np.all(sides >= 0, axis=0) | np.all(sides <= 0, axis=0)
    return yy[inside], xx[inside]


def patch_stats(lin_rgb: np.ndarray, y: np.ndarray, encoded: np.ndarray, quad: np.ndarray, index: int) -> PatchStats:
    rows, cols = _inside(np.asarray(quad, dtype=np.float64), y.shape)
    n = rows.size
    if n < 4:
        raise CheckerError(f"patch too small: {index + 1}")
    values = y[rows, cols].astype(np.float64)
    a = np.column_stack([np.ones(n), rows - rows.mean(), cols - cols.mean()])
    residual = values - a @ np.linalg.lstsq(a, values, rcond=None)[0]
    code = encoded[rows, cols].mean(axis=0, dtype=np.float64)
    return PatchStats(index, n, lin_rgb[rows, cols].mean(axis=0, dtype=np.float64), float(values.mean()),
                      float(math.sqrt(residual @ residual / (n - 3))), bool(code.max() >= CLIPPED_CODE), bool(code.max() <= CRUSHED_CODE))


def sample(img: BenchImage, fit: CheckerFit) -> list[PatchStats]:
    reach = math.ceil(fit.pitch_px)
    x0, y0 = np.maximum(np.floor(fit.centres.min(axis=0)).astype(int) - reach, 0)
    x1, y1 = np.ceil(fit.centres.max(axis=0)).astype(int) + reach + 1
    encoded = img.rgb[y0:y1, x0:x1]  # only the chart is decoded, not a whole 50 MP picture
    linear = colour.srgb_decode(encoded.astype(np.float64))
    y = linear @ colour.RGB_TO_XYZ[img.space][1]
    out = []
    for i in range(24):
        stats = patch_stats(linear, y, encoded, patch_region(fit, i) - [x0, y0], i)
        if stats.n < MIN_PATCH_PX:
            raise CheckerError(f"patch too small: {i + 1}")
        out.append(stats)
    return out


def checker_srgb() -> np.ndarray:
    """The reference colours as encoded sRGB, clipped to its gamut."""
    linear = colour.xyz_to_linear(colour.bradford_d50_to_d65(colour.lab_to_xyz(colour.CHECKER_LAB_D50)))
    return np.asarray(colour.srgb_encode(np.clip(linear, 0, 1)))


def render_checker(pitch_px: float = 60.0, gap: float = 0.15, colours_srgb=None, background: float = 0.35,
                   texture_seed: int = 2) -> tuple[np.ndarray, np.ndarray]:
    """(encoded sRGB image, true centres): the chart in a black frame on a textured background. gap is in pitches."""
    colours = checker_srgb() if colours_srgb is None else np.asarray(colours_srgb, dtype=np.float64)
    border = 0.35  # frame around the lattice cells, in pitches
    margin = 1.2 * pitch_px
    w, h = (math.ceil(2 * margin + (n + 2 * border) * pitch_px) for n in (6, 4))
    rng = np.random.default_rng(texture_seed)
    grain = np.kron(rng.normal(size=(h // 3 + 1, w // 3 + 1)), np.ones((3, 3)))[:h, :w]
    img = np.repeat(np.clip(background + 0.08 * grain, 0, 1)[..., None], 3, axis=2)
    y, x = np.mgrid[0:h, 0:w]

    def fill(cx, cy, half_w, half_h, value):
        cover = np.clip(half_w + 0.5 - np.abs(x - cx), 0, 1) * np.clip(half_h + 0.5 - np.abs(y - cy), 0, 1)
        rows, cols = np.nonzero(cover)
        c = cover[rows, cols][:, None]
        img[rows, cols] = img[rows, cols] * (1 - c) + np.asarray(value) * c

    first = margin + (border + 0.5) * pitch_px
    centres = first + LATTICE * pitch_px
    fill(*centres[CORNERS].mean(axis=0), (3 + border) * pitch_px, (2 + border) * pitch_px, 0.03)
    for centre, value in zip(centres, colours):
        fill(*centre, (1 - gap) / 2 * pitch_px, (1 - gap) / 2 * pitch_px, value)
    return img, centres


def warp(image: np.ndarray, h: np.ndarray, out_shape: tuple[int, int], fill: float) -> np.ndarray:
    """The image under the homography h (image px -> output px), sampled bilinearly."""
    yy, xx = np.mgrid[0:out_shape[0], 0:out_shape[1]]
    p = _project(np.linalg.inv(h), np.column_stack([xx.ravel(), yy.ravel()]))
    return bilinear(image, p[:, 0].reshape(out_shape), p[:, 1].reshape(out_shape), fill)


def preview(img: BenchImage, fit: CheckerFit, path: Path) -> None:
    """A JPEG of at most 1600 px with the sampled squares drawn and numbered."""
    pil = Image.fromarray(np.rint(img.rgb * 255).astype(np.uint8))
    pil.thumbnail((1600, 1600))
    s = pil.width / img.width
    draw = ImageDraw.Draw(pil)
    for i in range(24):
        quad = [tuple((p + 0.5) * s) for p in patch_region(fit, i)]
        draw.polygon(quad, outline=(255, 0, 255))
        draw.text(tuple((fit.centres[i] + 0.5) * s), str(i + 1), fill=(255, 0, 255), anchor="mm")
    pil.save(path, "JPEG", quality=90)

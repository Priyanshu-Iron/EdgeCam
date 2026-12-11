"""Lens shading check from flat-field frames (spec D7)."""
import numpy as np

from .cfa import split_planes

GRID_W, GRID_H = 64, 48
DUST_FRACTION = 0.25


def _cell_to_point_matrix(n: int, cells: int) -> np.ndarray:
    """(cells x cells) matrix mapping cell means (cells split as r*n//cells, so a cell's mean belongs at its centre
    (lo+hi-1)/2) to values at the corner-aligned grid points i*(n-1)/(cells-1): linear interpolation, with linear
    extrapolation from the two nearest cell centres beyond the first and last centre."""
    edges = [r * n // cells for r in range(cells + 1)]
    centres = np.array([(edges[r] + edges[r + 1] - 1) / 2 for r in range(cells)])
    points = np.arange(cells) * (n - 1) / (cells - 1)
    m = np.zeros((cells, cells))
    for i, x in enumerate(points):
        j = int(np.clip(np.searchsorted(centres, x) - 1, 0, cells - 2))
        t = (x - centres[j]) / (centres[j + 1] - centres[j])
        m[i, j], m[i, j + 1] = 1 - t, t
    return m


def flat_grid(frames: np.ndarray, blacks: np.ndarray, grid_w: int = GRID_W, grid_h: int = GRID_H) -> np.ndarray:
    """Black-subtracted flat-field levels on the spec M1 6.3 corner-aligned grid: value (r, c) belongs at plane
    coordinate (c*(planeW-1)/(gw-1), r*(planeH-1)/(gh-1)), the convention of the C++ pipeline and the DNG GainMap.
    Method: cell means (a cell mean belongs at its cell centre), then bilinear resampling from the cell centres to
    the grid points, extrapolating linearly at the edges. This keeps the full-cell averaging of the cell means, so
    noise stays comparable (a clipped or shrunk window at the border would be far noisier), and a dust cell still
    shows as a local outlier for gain_map's filter (it is only blended with its immediate neighbours, with weights
    near 1 in the interior where cell centres and grid points nearly coincide)."""
    frames = np.asarray(frames)
    blacks = np.asarray(blacks, dtype=np.float64)
    out = np.zeros((grid_h, grid_w, 4))
    for p in range(4):
        # Mean over frames of (plane - that frame's black), then cell means.
        acc = None
        for f, black in zip(frames, blacks):
            plane = split_planes(f)[p].astype(np.float64) - black[p]
            acc = plane if acc is None else acc + plane
        acc /= len(frames)
        ph, pw = acc.shape
        if ph < grid_h or pw < grid_w:
            raise ValueError("frame too small for the grid")
        ys = [r * ph // grid_h for r in range(grid_h + 1)]
        xs = [c * pw // grid_w for c in range(grid_w + 1)]
        cells = np.zeros((grid_h, grid_w))
        for r in range(grid_h):
            for c in range(grid_w):
                cells[r, c] = acc[ys[r]:ys[r + 1], xs[c]:xs[c + 1]].mean()
        out[..., p] = _cell_to_point_matrix(ph, grid_h) @ cells @ _cell_to_point_matrix(pw, grid_w).T
    return out


def _centre(grid: np.ndarray) -> np.ndarray:
    h, w = grid.shape[:2]
    rows = sorted({(h - 1) // 2, h // 2})
    cols = sorted({(w - 1) // 2, w // 2})
    return grid[np.ix_(rows, cols)].mean(axis=(0, 1))


def corner_to_centre(grid: np.ndarray) -> np.ndarray:
    corners = np.stack([grid[0, 0], grid[0, -1], grid[-1, 0], grid[-1, -1]]).mean(axis=0)
    return corners / _centre(grid)


def decide(raw_ratio: np.ndarray, hal_ratio: np.ndarray | None) -> tuple[bool | None, str | None]:
    raw_ratio = np.asarray(raw_ratio, dtype=np.float64)
    if not np.all(np.isfinite(raw_ratio)):
        return None, "degenerate flat field"
    p = int(np.argmin(raw_ratio))
    r = float(raw_ratio[p])
    if r >= 0.85:
        return True, None
    if r < 0.6:
        return False, None
    if hal_ratio is not None and abs(r * float(np.asarray(hal_ratio)[p]) - 1) <= 0.35:
        return False, None
    return None, "flat field neither flat nor matched by the HAL map"


def _median3(plane: np.ndarray) -> np.ndarray:
    padded = np.pad(plane, 1, mode="edge")
    h, w = plane.shape
    stack = [padded[dy:dy + h, dx:dx + w] for dy in range(3) for dx in range(3)]
    return np.median(np.stack(stack), axis=0)


def gain_map(grid: np.ndarray) -> np.ndarray:
    grid = np.asarray(grid, dtype=np.float64)
    med = np.stack([_median3(grid[..., p]) for p in range(4)], axis=-1)
    # A plain 3x3 median biases cells on a steep vignetting slope (worst at the edge, where the replicated
    # border outvotes the true neighbours), so the median replaces only cells that are clear outliers (dust).
    outlier = np.abs(grid - med) > DUST_FRACTION * np.abs(med)
    filtered = np.where(outlier, med, grid)
    return (_centre(filtered) / filtered).astype(np.float32)


def gain_map_checked(grid: np.ndarray, max_bad_fraction: float = 0.01):
    """gain_map with the store's guard (finite gains > 0). Returns (gains, note). Cells whose filtered level is <= 0 are
    clamped to the plane's largest valid gain and counted in the note; if the centre is <= 0 or more than
    max_bad_fraction of a plane's cells are bad, returns (None, reason)."""
    grid = np.asarray(grid, dtype=np.float64)
    med = np.stack([_median3(grid[..., p]) for p in range(4)], axis=-1)
    outlier = np.abs(grid - med) > DUST_FRACTION * np.abs(med)
    filtered = np.where(outlier, med, grid)
    centre = _centre(filtered)
    if not np.all(np.isfinite(centre)) or np.any(centre <= 0):
        return None, "flat field centre level is not above black"
    bad = ~(np.isfinite(filtered) & (filtered > 0))
    cells = grid.shape[0] * grid.shape[1]
    if np.any(bad.sum(axis=(0, 1)) > max_bad_fraction * cells):
        return None, f"{int(bad.sum())} cells of the flat field are not above black"
    with np.errstate(divide="ignore", invalid="ignore"):
        gains = centre / np.where(bad, 1.0, filtered)
    for p in range(4):
        if bad[..., p].any():
            gains[..., p][bad[..., p]] = gains[..., p][~bad[..., p]].max()
    gains = gains.astype(np.float32)
    if not (np.all(np.isfinite(gains)) and np.all(gains > 0)):
        return None, "gain map is not finite and positive"
    note = f"{int(bad.sum())} cell{'s' if bad.sum() != 1 else ''} not above black clamped to the plane's largest gain" if bad.any() else None
    return gains, note

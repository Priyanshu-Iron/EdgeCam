import pathlib
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import shading  # noqa: E402

H, W = 384, 512
GAINS = (1.0, 0.9, 0.8, 1.0)
BLACK = 64.0
CENTRE = 400.0
MSG = "flat field neither flat nor matched by the HAL map"


def vignette(k):
    y, x = np.mgrid[0:H, 0:W].astype(np.float64)
    rho2 = ((x - (W - 1) / 2) ** 2 + (y - (H - 1) / 2) ** 2) / (((W - 1) / 2) ** 2 + ((H - 1) / 2) ** 2)
    return 1 - k * rho2


def signal(k):
    """Noise-free signal image, per-channel gains by CFA position."""
    s = CENTRE * vignette(k)
    for p in range(4):
        s[p // 2::2, p % 2::2] *= GAINS[p]
    return s


def make_frames(k, n=4, seed=1, sigma=2):
    rng = np.random.default_rng(seed)
    s = signal(k)
    return np.stack([np.round(s + BLACK + rng.normal(0, sigma, s.shape)).astype(np.uint16) for _ in range(n)])


def analytic_cells(k, gw=64, gh=48):
    s = signal(k)
    out = np.zeros((gh, gw, 4))
    for p in range(4):
        plane = s[p // 2::2, p % 2::2]
        ph, pw = plane.shape
        for r in range(gh):
            for c in range(gw):
                out[r, c, p] = plane[r * ph // gh:(r + 1) * ph // gh, c * pw // gw:(c + 1) * pw // gw].mean()
    return out


def grid_for(k):
    return shading.flat_grid(make_frames(k), np.full((4, 4), BLACK))


def test_grid_shape_and_ratio_matches_analytic():
    grid = grid_for(0.75)
    assert grid.shape == (48, 64, 4)
    expected = shading.corner_to_centre(analytic_cells(0.75))
    got = shading.corner_to_centre(grid)
    assert np.all(np.abs(got - expected) < 0.03)
    assert np.all(np.abs(got - 0.25) < 0.08)
    assert shading.decide(got, None) == (False, None)


def test_flat_lens():
    ratio = shading.corner_to_centre(grid_for(0.0))
    assert np.all(np.abs(ratio - 1) < 0.02)
    assert shading.decide(ratio, None) == (True, None)


def test_midrange_needs_hal():
    ratio = shading.corner_to_centre(grid_for(0.3))
    assert np.all(np.abs(ratio - 0.72) < 0.05)
    assert shading.decide(ratio, np.full(4, 0.5)) == (None, MSG)
    assert shading.decide(ratio, np.full(4, 1 / 0.72)) == (False, None)


def test_gain_map_flattens():
    grid = grid_for(0.75)
    gm = shading.gain_map(grid)
    assert gm.shape == grid.shape and gm.dtype == np.float32
    flat = gm * grid
    for p in range(4):
        centre = GAINS[p] * CENTRE
        assert np.all(np.abs(flat[..., p] / centre - 1) < 0.02)


def test_gain_map_ignores_dust():
    grid = grid_for(0.75)
    clean = shading.gain_map(grid)
    dusty = grid.copy()
    dusty[20, 30] *= 0.1
    got = shading.gain_map(dusty)
    assert np.all(np.abs(got[20, 30] / clean[20, 30] - 1) < 0.02)


def test_degenerate():
    assert shading.decide(np.array([np.nan] * 4), None) == (None, "degenerate flat field")


def test_corner_to_centre_even_and_odd_grid():
    g = np.ones((5, 7, 4))
    assert shading.corner_to_centre(g).tolist() == [1.0] * 4


def _sample_spec63(grid, x, y, plane_w, plane_h):
    """Independent spec 6.3 sampler: grid point i at plane coordinate i*(plane_w-1)/(gw-1); bilinear."""
    gh, gw = grid.shape[:2]
    gx = x * (gw - 1) / (plane_w - 1)
    gy = y * (gh - 1) / (plane_h - 1)
    x0, y0 = min(int(gx), gw - 2), min(int(gy), gh - 2)
    fx, fy = gx - x0, gy - y0
    return ((1 - fy) * ((1 - fx) * grid[y0, x0] + fx * grid[y0, x0 + 1])
            + fy * ((1 - fx) * grid[y0 + 1, x0] + fx * grid[y0 + 1, x0 + 1]))


def test_grid_values_sit_on_spec_63_corner_aligned_points():
    k = 0.75
    frames = make_frames(k, n=8, sigma=0.5)  # low noise: the test is about position, not noise
    grid = shading.flat_grid(frames, np.full((len(frames), 4), BLACK))
    ph, pw = H // 2, W // 2
    for raw_x, raw_y in [(0, 0), (W - 2, 0), (0, H - 2), (W - 2, H - 2), (100, 60), (300, 200), (255, 190), (20, 350)]:
        px, py = raw_x / 2, raw_y / 2  # plane coordinate of the raw pixel
        got = _sample_spec63(grid, px, py, pw, ph)
        # True black-subtracted level of plane p at that plane coordinate (raw coord of the plane sample).
        for p in range(4):
            rx, ry = 2 * px + p % 2, 2 * py + p // 2
            rho2 = ((rx - (W - 1) / 2) ** 2 + (ry - (H - 1) / 2) ** 2) / (((W - 1) / 2) ** 2 + ((H - 1) / 2) ** 2)
            true = CENTRE * GAINS[p] * (1 - k * rho2)
            assert abs(got[p] / true - 1) < 0.005, (raw_x, raw_y, p, got[p], true)

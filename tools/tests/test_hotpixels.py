import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import hotpixels as hp

H, W, BLACK, ISO = 384, 512, 64, 1600
EXPOSURES = [0.01, 0.1, 0.25, 1.0, 2.0]
PIXELS = {(101, 37): (0.0, 5.0), (200, 101): (3.0, 0.0), (7, 300): (1.0, 2.0)}  # (y, x): (offset, rate)


def _set(rng, t, cosmic=None, n=6):
    base = BLACK + rng.normal(size=(n, H, W)) * 2.0
    for (y, x), (off, rate) in PIXELS.items():
        base[:, y, x] += ISO / 100 * (off + rate * t)
    if cosmic:
        base[0, cosmic[0], cosmic[1]] += 3000
    frames = np.clip(np.rint(base), 0, 65535).astype(np.uint16)
    return hp.DarkSet(ISO, int(t * 1e9), frames, np.full((n, 4), float(BLACK)))


def _sets(ts, **kw):
    rng = np.random.default_rng(5)
    return [_set(rng, t, **kw) for t in ts]


def _check(rec):
    assert [(int(r["y"]), int(r["x"])) for r in rec] == sorted(PIXELS)
    for r in rec:
        off, rate = PIXELS[(int(r["y"]), int(r["x"]))]
        assert float(r["offsetDn100"]) == pytest.approx(off, rel=0.1, abs=0.1)
        assert float(r["rateDnPerS100"]) == pytest.approx(rate, rel=0.1, abs=0.1)


def test_full_ladder_finds_exactly_the_injected_pixels():
    _check(hp.detect_and_fit(_sets(EXPOSURES)))


def test_two_sets_suffice():
    _check(hp.detect_and_fit(_sets([0.01, 2.0])))


def test_single_set_gives_offset_only():
    rec = hp.detect_and_fit(_sets([2.0]))
    assert len(rec) == 3
    for r in rec:
        off, rate = PIXELS[(int(r["y"]), int(r["x"]))]
        assert float(r["rateDnPerS100"]) == 0.0
        assert float(r["offsetDn100"]) == pytest.approx(off + rate * 2.0, rel=0.1)


def test_cosmic_ray_in_one_frame_is_ignored():
    sets = _sets([0.01, 2.0], cosmic=(50, 60))
    assert (50, 60) not in [(int(r["y"]), int(r["x"])) for r in hp.detect_and_fit(sets)]
    assert hp.hot_count(sets[0]) == 2  # B and C; A is cold at 10 ms, the cosmic ray is not


def test_excess_map_shape_and_sigma():
    ds = _sets([2.0])[0]
    excess, sigma = hp.excess_map(ds)
    assert excess.shape == (H, W) and excess.dtype == np.float32
    assert sigma.shape == (4,) and np.all(sigma >= 0.5)
    assert excess[101, 37] == pytest.approx(160.0, rel=0.1)


# Mirrors core HotPixelVerdictTest case for case (reason strings reach the profile override).
@pytest.mark.parametrize("off,on,dark,expected", [
    (40, 10, 1.0, ("works", None)),
    (20, 10, 1.0, ("works", None)),
    (20, 0, 1.0, ("works", None)),
    (19, 5, 1.0, ("inconclusive", "too few hot pixels to compare")),
    (40, 35, 1.0, ("does_not_work", None)),
    (50, 40, 1.0, ("does_not_work", None)),
    (50, 39, 1.0, ("inconclusive", "difference between thresholds")),
    (40, 25, 1.0, ("inconclusive", "difference between thresholds")),
    (5, 3, 1.0, ("inconclusive", "too few hot pixels to compare")),
    (40, 10, 30.0, ("inconclusive", "dark frames are not dark")),
    (40, 10, float("nan"), ("inconclusive", "measurement invalid")),
    (40, 10, float("inf"), ("inconclusive", "measurement invalid")),
    (40, 10, float("-inf"), ("inconclusive", "measurement invalid")),
])
def test_hal_verdict(off, on, dark, expected):
    assert hp.hal_hot_pixel_verdict(off, on, dark) == expected


def test_hal_verdict_rejects_negative_counts():
    with pytest.raises(ValueError):
        hp.hal_hot_pixel_verdict(-1, 0, 1.0)
    with pytest.raises(ValueError):
        hp.hal_hot_pixel_verdict(0, -1, 1.0)

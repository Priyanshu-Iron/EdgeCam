import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import colorchecker as cc, colour
from edgecam_tools.bench_image import BenchImage


def bench(rgb, space="srgb"):
    rgb = np.clip(rgb, 0, 1).astype(np.float32)
    return BenchImage(pathlib.Path("synthetic.png"), rgb, space, rgb.shape[1], rgb.shape[0], {})


def _apply(h, p):
    q = np.column_stack([p, np.ones(len(p))]) @ h.T
    return q[:, :2] / q[:, 2:]


def placed(k=0, scale=1.2, keystone=0.03, noise=0.01, canvas=(1200, 1600), **render):
    """render_checker turned by 90 k + 5 degrees with a keystone (one side `keystone` smaller), centred on a canvas."""
    img, centres = cc.render_checker(**render)
    h, w = img.shape[:2]
    a = np.radians(90 * k + 5)
    c, s = scale * np.cos(a), scale * np.sin(a)
    p = keystone / w
    centre = np.array([[1, 0, -w / 2], [0, 1, -h / 2], [0, 0, 1.0]])
    tilt = np.array([[1, 0, 0], [0, 1, 0], [p, 0, 1.0]])
    turn = np.array([[c, -s, canvas[1] / 2], [s, c, canvas[0] / 2], [0, 0, 1.0]])
    m = turn @ tilt @ centre
    out = cc.warp(img, m, canvas, 0.35)
    if noise:
        out = out + np.random.default_rng(5).normal(0, noise, out.shape)
    return bench(out), _apply(m, centres)


@pytest.mark.parametrize("k", range(4))
def test_detect_rotations(k):
    img, truth = placed(k)
    fit = cc.detect(img)
    assert fit.inliers >= 18 and not fit.manual
    assert np.hypot(*(fit.centres - truth).T).max() < 0.05 * fit.pitch_px
    assert fit.pitch_px == pytest.approx(72, rel=0.05)


@pytest.mark.parametrize("gap", [0.08, 0.15])
@pytest.mark.parametrize("pitch", [40.0, 90.0])
def test_detect_gap_sizes(gap, pitch):
    img, truth = cc.render_checker(pitch_px=pitch, gap=gap)
    fit = cc.detect(bench(img))
    assert np.hypot(*(fit.centres - truth).T).max() < 0.05 * pitch


def test_detect_large_image():
    img, truth = placed(1, scale=2.4, canvas=(2000, 2600))
    fit = cc.detect(img)
    assert np.hypot(*(fit.centres - truth).T).max() < 0.05 * fit.pitch_px


def test_detect_none():
    with pytest.raises(cc.CheckerError, match="not found"):
        cc.detect(bench(np.full((600, 800, 3), 0.5)))
    grey, _ = cc.render_checker(colours_srgb=np.full((24, 3), 0.5))
    with pytest.raises(cc.CheckerError, match="orientation ambiguous"):
        cc.detect(bench(grey))


def test_mirrored_is_ambiguous():
    img, _ = cc.render_checker()
    with pytest.raises(cc.CheckerError, match="orientation ambiguous"):
        cc.detect(bench(img[:, ::-1]))


def test_manual_corners():
    img, truth = placed(0)
    fit = cc.detect(img, truth[[0, 5, 18, 23]])
    assert fit.manual and fit.inliers == 24
    assert np.hypot(*(fit.centres - truth).T).max() < 0.5


def test_sample_colours():
    img, _ = placed(0, noise=0)
    patches = cc.sample(img, cc.detect(img))
    want = colour.srgb_decode(cc.checker_srgb())
    assert [p.index for p in patches] == list(range(24))
    for p, rgb in zip(patches, want):
        assert np.abs(p.rgb - rgb).max() < 0.003
        assert p.sigma_y < 1e-3 and p.n >= 400


def test_patch_too_small():
    img, truth = cc.render_checker(pitch_px=12.0)
    img = bench(img)
    with pytest.raises(cc.CheckerError, match="patch too small: 1"):
        cc.sample(img, cc.detect(img, truth[[0, 5, 18, 23]]))


def _whole(h, w):
    return np.array([(-0.5, -0.5), (w - 0.5, -0.5), (w - 0.5, h - 0.5), (-0.5, h - 0.5)])


def test_plane_removed_sigma():
    x = np.arange(64)[None, :] / 63 - 0.5
    y = 0.18 + 0.018 * x + np.random.default_rng(1).normal(0, 0.009, (64, 64))
    rgb = np.repeat(y[..., None], 3, axis=2)
    p = cc.patch_stats(rgb, y, colour.srgb_encode(rgb), _whole(64, 64), 3)
    assert p.n == 4096 and p.index == 3
    assert p.sigma_y == pytest.approx(0.009, rel=0.02) and p.y == pytest.approx(0.18, abs=1e-3)


def test_flags():
    def stats(encoded):
        e = np.broadcast_to(np.array(encoded, dtype=float), (30, 30, 3))
        lin = colour.srgb_decode(e)
        return cc.patch_stats(lin, lin.mean(axis=2), e, _whole(30, 30), 0)

    assert stats((0.5, 0.99, 0.5)).clipped and not stats((0.5, 0.97, 0.5)).clipped
    assert stats((1 / 255,) * 3).crushed_code and not stats((1 / 255, 1 / 255, 3 / 255)).crushed_code


def test_preview(tmp_path):
    img, _ = placed(2)
    cc.preview(img, cc.detect(img), tmp_path / "p.jpg")
    from PIL import Image
    with Image.open(tmp_path / "p.jpg") as im:
        assert im.format == "JPEG" and max(im.size) <= 1600

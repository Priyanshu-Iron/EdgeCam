import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.detail import band_copower, detail_verdict, mosaic_kind, upscale2x

N = 2048
NOISE = 4.0


def _scene(seed=1, cutoff=0.2):
    """Band-limited random scene, in full-resolution pixels; no content above `cutoff` cycles per pixel."""
    rng = np.random.default_rng(seed)
    spectrum = np.fft.fft2(rng.standard_normal((N, N)))
    fy = np.fft.fftfreq(N)[:, None]
    fx = np.fft.fftfreq(N)[None, :]
    spectrum[np.hypot(fy, fx) > cutoff] = 0
    s = np.fft.ifft2(spectrum).real
    return 2000 + 300 * s / s.std()


def _noisy(img, rng):
    return img + rng.normal(0, NOISE, img.shape)


def _binned(scene):
    return scene.reshape(N // 2, 2, N // 2, 2).mean(axis=(1, 3))


def _green(frame):
    return frame[0::2, 1::2]  # RGGB first green plane


def _pairs(kind, seed=5):
    rng = np.random.default_rng(seed)
    scene = _scene()
    binned = _binned(scene)
    if kind == "true":
        full = scene
    elif kind == "fake":
        # firmware-style fake: the binned frame's green plane upscaled 2x, placed in every plane of a full-size mosaic
        up = upscale2x(_green(binned))
        full = np.empty((N, N))
        for r in (0, 1):
            for c in (0, 1):
                full[r::2, c::2] = up
    else:
        full = np.full((N, N), 2000.0)
        binned = np.full((N // 2, N // 2), 2000.0)
    return [_noisy(full, rng) for _ in range(2)], [_noisy(binned, rng) for _ in range(2)]


def test_true_pair_works():
    (fa, fb), (ba, bb) = _pairs("true")
    verdict, ev = detail_verdict(fa, fb, ba, bb)
    assert verdict == "works"
    assert ev["mosaic"] == "bayer"
    assert ev["ratio"] > 2.0


def test_fake_pair_does_not_work():
    (fa, fb), (ba, bb) = _pairs("fake")
    verdict, ev = detail_verdict(fa, fb, ba, bb)
    assert verdict == "does_not_work"
    assert ev["ratio"] <= 2.0


def test_noise_only_does_not_work():
    (fa, fb), (ba, bb) = _pairs("noise")
    verdict, _ = detail_verdict(fa, fb, ba, bb)
    assert verdict == "does_not_work"


def _mosaic(layout, rng, size=256):
    base = 1000 + rng.normal(0, 20, (size, size))
    gains = np.zeros((4, 4))
    r, g, b = 1.0, 0.5, 0.3
    if layout == "bayer":
        gains = np.tile(np.array([[r, g], [g, b]]), (2, 2))
    elif layout == "quad":
        gains = np.kron(np.array([[r, g], [g, b]]), np.ones((2, 2)))
    else:
        gains = rng.uniform(0.2, 1.0, (4, 4))
    return base * np.tile(gains, (size // 4, size // 4))


@pytest.mark.parametrize("layout,expected", [("bayer", "bayer"), ("quad", "quad_bayer"), ("random", "unknown")])
def test_mosaic_kind(layout, expected):
    assert mosaic_kind(_mosaic(layout, np.random.default_rng(3))) == expected


def test_band_copower_sinusoid():
    x = np.arange(512)
    wave = lambda f: np.tile(np.sin(2 * np.pi * f * x), (512, 1))
    assert band_copower(wave(0.3), wave(0.3)) >= 100 * band_copower(wave(0.1), wave(0.1))


def test_unknown_mosaic_is_inconclusive():
    rng = np.random.default_rng(3)
    f = _mosaic("random", rng)
    verdict, ev = detail_verdict(f, f, f, f)
    assert verdict == "inconclusive" and ev["mosaic"] == "unknown"


def test_quad_bayer_detail_repeats_across_frames():
    rng = np.random.default_rng(4)
    scene = 1000 + 200 * rng.standard_normal((256, 256))
    quad = lambda s, noise: s * np.tile(np.kron(np.array([[1.0, 0.5], [0.5, 0.3]]), np.ones((2, 2))), (64, 64)) + rng.normal(0, noise, s.shape)
    a, b = quad(scene, 3), quad(scene, 3)
    assert detail_verdict(a, b, a, b)[0] == "works"
    noise_a = quad(np.full((256, 256), 1000.0), 10)
    noise_b = quad(np.full((256, 256), 1000.0), 10)
    verdict, ev = detail_verdict(noise_a, noise_b, noise_a, noise_b)
    assert verdict == "does_not_work" and abs(ev["correlation"]) < 0.3

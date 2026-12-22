import json
import pathlib
import subprocess
import sys

import numpy as np
import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import astro_metrics as am
from edgecam_tools import synth_sky


def _peak_to_flux(peak, fwhm):
    return np.asarray(peak) * 2 * np.pi * (fwhm / 2.3548) ** 2


def _field(shape=(512, 512), n=(12, 10), fwhm=2.5, amplitude=(100, 1000), level=100.0, noise=5.0, seed=11):
    """Stars on a jittered grid, sampled at pixel centres so the image's own FWHM is `fwhm` (a pixel aperture would widen it to 2.59)."""
    rng = np.random.default_rng(seed)
    gx = (np.arange(n[0]) + 0.5) * shape[1] / n[0]
    gy = (np.arange(n[1]) + 0.5) * shape[0] / n[1]
    xy = np.array([(x, y) for y in gy for x in gx]) + rng.uniform(-5, 5, (n[0] * n[1], 2))
    amp = rng.uniform(*amplitude, len(xy))
    img = level + synth_sky.render_stars(shape, xy, _peak_to_flux(amp, fwhm), fwhm, supersample=1) + rng.normal(0, noise, shape)
    return img, xy, amp


def test_background_flat():
    bg, noise = am.background(100 + np.random.default_rng(3).normal(0, 5, (512, 512)))
    assert bg.shape == noise.shape == (512, 512)
    assert np.median(bg) == pytest.approx(100, abs=0.2)
    assert np.median(noise) == pytest.approx(5, rel=0.03)


def test_background_gradient():
    y, x = np.indices((256, 256))
    img = 100 + 0.1 * x + np.random.default_rng(3).normal(0, 1, (256, 256))
    bg, _ = am.background(img)
    assert np.abs(bg - (100 + 0.1 * x))[20:-20, 20:-20].max() < 0.6


def test_fit_gaussian():
    img = 10 + synth_sky.render_stars((40, 40), np.array([[20.3, 18.6]]), np.array([5000.0]), 3.0)
    f = am.fit_gaussian(img, 20, 19)
    assert (f["x0"], f["y0"]) == pytest.approx((20.3, 18.6), abs=0.01) and f["C"] == pytest.approx(10, abs=1.0)
    assert f["fwhm"] == pytest.approx(3.0, rel=0.03) and f["fwhm"] == pytest.approx(2.3548 * f["sigma"], rel=1e-4)
    assert am.fit_gaussian(np.full((40, 40), 5.0), 20, 20) is None


def test_measure_stars():
    img, xy, _ = _field()
    m = am.measure(img, plate_scale=74.2)
    assert 119 <= m["star_count"] <= 121 and m["star_count"] == len(m["stars"])
    assert m["median_fwhm_px"] == pytest.approx(2.5, rel=0.03)
    assert m["median_fwhm_arcsec"] == pytest.approx(m["median_fwhm_px"] * 74.2)
    got = np.array([(s["x"], s["y"]) for s in m["stars"]])
    d = np.hypot(*(got[:, None] - xy[None]).transpose(2, 0, 1)).min(axis=1)
    matched = d[d < 1]
    assert len(matched) >= 119 and np.sqrt(np.mean(matched**2)) <= 0.1
    assert m["sky_noise"] == pytest.approx(5.0, rel=0.03)
    assert m["sky_noise_rel"] == pytest.approx(m["sky_noise"] / m["sky_level"]) and m["sky_level"] == pytest.approx(100, abs=0.5)
    assert am.measure(img)["median_fwhm_arcsec"] is None


def test_saturation_and_mask():
    img, xy, _ = _field()
    bright = np.zeros(len(xy))
    bright[::12] = 4000
    clipped = np.minimum(img + synth_sky.render_stars(img.shape, xy, _peak_to_flux(bright, 2.5), 2.5), 1000)
    full = am.measure(np.minimum(img, 900))["star_count"]
    m = am.measure(clipped, saturation=1000)
    got = np.array([(s["x"], s["y"]) for s in m["stars"]])
    for star in xy[::12]:
        assert np.hypot(*(got - star).T).min() > 3
    assert m["star_count"] <= full - 10
    mask = np.zeros(img.shape, bool)
    mask[256:] = True
    assert abs(am.measure(img, mask=mask)["star_count"] - 60) <= 2


def test_hot_pixels_raw():
    rng = np.random.default_rng(5)
    h, w = 384, 512
    raw = 200 + rng.normal(0, 4, (h, w))
    cells = [(x, y) for y in range(32, h - 30, 40) for x in range(32, w - 30, 40)]
    picked = [cells[i] for i in rng.permutation(len(cells))[:60]]
    hot = [(int(x + rng.integers(-8, 9)), int(y + rng.integers(-8, 9))) for x, y in picked[:40]]
    stars = np.array(picked[40:], dtype=float) + rng.uniform(-8, 8, (20, 2))
    for x, y in hot:
        raw[y, x] += 200
    raw += synth_sky.render_stars((h, w), stars, _peak_to_flux(rng.uniform(80, 400, 20), 3.0), 3.0)
    raw = np.clip(np.rint(raw), 0, 1023).astype(np.uint16)
    assert sorted(am.hot_pixels_raw(raw, 64.0, "GBRG")) == sorted(hot)
    assert abs(am.measure(am.grey_from_bayer(raw, 64.0))["star_count"] - 20) <= 1


def test_hot_pixels_finished():
    rgb = np.full((256, 256, 3), 0.05)
    dots = [(20 + 22 * i, 30 + 17 * i) for i in range(10)]
    for x, y in dots:
        rgb[y, x, 0] = 0.55
    stars = np.array([(200.0 - 17 * i + 0.3, 20.0 + 22 * i + 0.4) for i in range(10)])
    rgb += synth_sky.render_stars((256, 256), stars, _peak_to_flux(np.full(10, 0.5), 2.5), 2.5)[..., None]
    y = rgb @ [0.2126, 0.7152, 0.0722]
    bg, noise = am.background(y)
    assert sorted(am.hot_pixels_finished(rgb, bg, noise)) == sorted(dots)


def _log():
    s = 1_000_000_000
    t0 = 5_000 * s
    temps = [{"timestampNs": t0 + 10 * k * s, "source": "battery", "value": 30 + 0.1 * k} for k in range(61)]
    temps += [{"timestampNs": t0 + 100 * s, "source": "thermalStatus", "value": 2.0}]
    astro = {"subFrames": [{"index": i, "firstTimestampNs": t0 + i * 100 * s, "lastTimestampNs": t0 + (i * 100 + 90) * s, "rho": r}
                           for i, r in ((1, 1.5), (0, 1.0), (2, None))],
             "heatEvents": [{"atNs": t0 + 300 * s, "from": "RUN", "to": "THROTTLE", "reason": "battery"},
                            {"atNs": t0 + 500 * s, "from": "THROTTLE", "to": "RUN", "reason": "calm"}]}
    return astro, {"temperatures": temps}


def test_temperature_timeline(tmp_path):
    t = am.temperature_timeline(*_log())
    assert t["summary"]["battery"]["slopePerMin"] == pytest.approx(0.6, abs=1e-6)
    assert t["summary"]["battery"]["max"] == pytest.approx(36.0)
    assert t["secondsPerState"] == pytest.approx({"RUN": 400, "THROTTLE": 200})
    assert [r["rho"] for r in t["rho"]] == [1.0, 1.5, None]
    assert t["series"]["thermalStatus"] == [[100.0, 2.0]]
    assert t["states"] == [[0.0, "RUN"], [300.0, "THROTTLE"], [500.0, "RUN"]]
    am.plot_timeline(t, tmp_path / "t.png")
    assert (tmp_path / "t.png").stat().st_size > 1000


def test_cli(tmp_path):
    spec = synth_sky.SkySpec(width=256, height=192, fx=300.0, frames=1, frame_interval_s=4.0, pole=(0.0, -0.6, 0.8), rate_rad_per_frame=0.0,
                             stars=12, flux_min=2000, flux_max=5000, fwhm_raw=3.0, sky_dn=40.0, a=0.5, b=4.0, hot=[(60, 70, 400.0)])
    synth_sky.write_sky_burst(spec, tmp_path / "b")
    dng = next((tmp_path / "b").glob("*.dng"))
    cli, out = [sys.executable, str(TOOLS / "astro_metrics.py")], tmp_path / "m.json"
    r = subprocess.run(cli + [str(dng), "--plate-scale", "74.2", "--out", str(out)], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    doc = json.loads(out.read_text())
    assert set(doc) == {"star_count", "median_fwhm_px", "median_fwhm_arcsec", "sky_noise", "sky_noise_rel", "hot_pixels"}
    assert doc["star_count"] >= 6 and doc["hot_pixels"] == 1
    # Relative noise needs the black level, which this DNG lacks and burst.json has: sky 40 DN, not 104.
    assert doc["sky_noise_rel"] == pytest.approx(np.sqrt((0.5 * 40 + 4) / 4) / 40, rel=0.15)
    r = subprocess.run(cli + [str(tmp_path / "none.dng"), "--out", str(out)], capture_output=True, text=True)
    assert r.returncode == 2 and "none.dng" in r.stderr

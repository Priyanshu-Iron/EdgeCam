import dataclasses
import json
import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import burst, synth_sky

SPEC = synth_sky.SkySpec(width=256, height=192, fx=300.0, frames=3, frame_interval_s=4.0, pole=(0.0, -0.6, 0.8),
                         rate_rad_per_frame=0.01, stars=40, flux_min=500, flux_max=5000, fwhm_raw=3.0, sky_dn=40.0, a=0.5, b=4.0)


def test_render_flux_and_centroid():
    img = synth_sky.render_stars((60, 80), np.array([[40.3, 25.7]]), np.array([1000.0]), 3.0)
    assert img.sum() == pytest.approx(1000, rel=0.005)
    y, x = np.indices(img.shape)
    assert (x * img).sum() / img.sum() == pytest.approx(40.3, abs=0.01)
    assert (y * img).sum() / img.sum() == pytest.approx(25.7, abs=0.01)


def test_rotation_and_pole():
    axis = np.array([0.0, -0.6, 0.8])
    r = synth_sky.rotation(axis, 0.3)
    assert np.abs(r @ r.T - np.eye(3)).max() < 1e-12 and np.linalg.det(r) == pytest.approx(1.0, abs=1e-12)
    assert np.trace(r) == pytest.approx(1 + 2 * np.cos(0.3), abs=1e-12)
    # Right-handed: about +z, x turns towards y.
    assert synth_sky.rotation((0, 0, 1), np.pi / 2) @ [1, 0, 0] == pytest.approx([0, 1, 0], abs=1e-12)
    pole = [synth_sky.project((synth_sky.rotation(axis, SPEC.rate_rad_per_frame * n) @ axis)[None], SPEC.fx, 127.5, 95.5)[0] for n in range(3)]
    assert np.abs(np.array(pole) - pole[0]).max() < 1e-9


def test_make_sky_truth():
    spec = dataclasses.replace(SPEC, hot=[(100, 50, 300.0), (31, 120, 500.0)])
    frames, truth = synth_sky.make_sky(spec)
    assert len(frames) == 3 and frames[0].dtype == np.uint16 and frames[0].shape == (192, 256)
    positions = np.array(truth["positions"])
    assert positions.shape == (3, 40, 2)
    rays = np.array(truth["rays"])
    cx, cy = truth["intrinsics"][2:]
    assert np.abs(positions[0] - synth_sky.project(rays, spec.fx, cx, cy)).max() < 1e-9
    turned = rays @ np.array(truth["rotations"][2]).T
    assert np.abs(positions[2] - synth_sky.project(turned, spec.fx, cx, cy)).max() < 1e-9
    gaps = np.hypot(*(positions[0][:, None] - positions[0][None]).transpose(2, 0, 1)) + np.eye(40) * 99
    assert gaps.min() >= 12
    clean, _ = synth_sky.make_sky(dataclasses.replace(spec, hot=[]))
    for x, y, excess in spec.hot:
        d = float(frames[0][y, x]) - float(clean[0][y, x])
        assert abs(d - excess) < 6 * np.sqrt(spec.a * (excess + 40) + spec.b) + 1


def test_satellite_and_foreground():
    base = dataclasses.replace(SPEC, horizon=(140.0, 6.0, 90.0), lights=3)
    plain, truth = synth_sky.make_sky(base)
    trail, truth2 = synth_sky.make_sky(dataclasses.replace(base, satellite=(1, 60.0)))
    assert np.array_equal(plain[0], trail[0]) and np.array_equal(plain[2], trail[2])
    y, x = np.nonzero(plain[1] != trail[1])
    (x0, y0), (x1, y1) = truth2["satellite"]["line"]
    distance = np.abs((x1 - x0) * (y - y0) - (y1 - y0) * (x - x0)) / np.hypot(x1 - x0, y1 - y0)
    assert len(x) > 200 and distance.max() <= 1.5
    mask = truth["foreground"]
    assert mask.shape == (192, 256) and not mask[:134].any() and mask[147:].all()
    assert not mask[y, x].any()


def test_write_sky_burst(tmp_path):
    truth = synth_sky.write_sky_burst(SPEC, tmp_path)
    doc = burst.load_manifest(tmp_path)
    frames, _ = synth_sky.make_sky(SPEC)
    assert len(doc["frames"]) == 3
    for entry, frame in zip(doc["frames"], frames):
        assert entry["coaddCount"] == 1
        assert np.array_equal(burst.read_dng(tmp_path / entry["file"]), frame)
    astro = json.loads((tmp_path / "astro.json").read_text())
    assert astro["intrinsics"] == [300.0, 300.0, 127.5, 95.5] == truth["intrinsics"]
    saved = json.loads((tmp_path / "truth.json").read_text())
    assert np.allclose(saved["positions"], truth["positions"])

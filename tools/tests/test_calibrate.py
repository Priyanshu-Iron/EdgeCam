import json
import os
import pathlib
import sys
import tracemalloc

import numpy as np
import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

import calibrate  # noqa: E402
from edgecam_tools import burst, calib_store, noise_fit, shading, synth_calibration  # noqa: E402

DATA = pathlib.Path(os.environ.get("EDGECAM_DATA", pathlib.Path.home() / "EdgeCamData"))
PROFILE = DATA / "profile" / "device_profile.json"
BURSTS = DATA / "bursts"
real_data = pytest.mark.skipif(not PROFILE.exists(), reason="no pulled M0 data under $EDGECAM_DATA")


def hot_list(n):
    rng = np.random.default_rng(3)
    cells = rng.choice(60 * 40, size=n, replace=False)
    return [(int(c % 60) * 16 + 10, int(c // 60) * 16 + 10, 5.0, 8.0) for c in cells]


def truth(**over):
    t = {"cfa": "GBRG", "isos": [100, 1600], "a": [0.1, 1.6], "b": [0.5, 8.0], "vignette_k": 0.75,
         "hal_corner_gain": 3.5, "hot": hot_list(24), "ladder_exposures_ns": [10_000_000, 250_000_000, 2_000_000_000],
         "hq_suppresses": True}
    t.update(over)
    return t


def run_calibrate(tmp_path, run, **extra):
    out = tmp_path / "store"
    overrides = tmp_path / "overrides.json"
    code = calibrate.main(["--runs", str(run), "--out", str(out), "--overrides", str(overrides)])
    return code, out, overrides


def read_doc(out):
    return json.loads((out / "0" / "calibration.json").read_text())


@pytest.fixture(scope="module")
def e2e(tmp_path_factory):
    tmp = tmp_path_factory.mktemp("e2e")
    run = synth_calibration.write_synthetic_run(tmp / "runs", truth())
    code, out, overrides = run_calibrate(tmp, run)
    return code, out, overrides


def test_synthetic_run_end_to_end(e2e):
    code, out, overrides = e2e
    assert code == 0
    assert calib_store.validate(out / "0") == []
    doc = read_doc(out)
    t = truth()
    assert [e["iso"] for e in doc["noise"]["isos"]] == [100, 1600]
    for entry, a, b in zip(doc["noise"]["isos"], t["a"], t["b"]):
        assert entry["a"] == pytest.approx([a] * 4, rel=0.05)
        assert entry["b"] == pytest.approx([b] * 4, rel=0.05)
    assert doc["shading"]["rawShadingApplied"] is False
    assert doc["shading"]["status"] == "measured"
    assert doc["shading"]["gridWidth"] == 64 and doc["shading"]["gridHeight"] == 48
    assert doc["hotPixels"]["count"] == 24
    assert doc["halHotPixelCorrection"]["verdict"] == "works"
    assert doc["colour"]["status"] == "skipped"
    assert any(s["item"] == "colour" for s in doc["skipped"])
    assert doc["source"] == "calibration-run"
    assert doc["noise"]["isos"][1]["halRatio"] == pytest.approx(0.5, abs=0.05)
    assert doc["noise"]["darkCurrent"][0]["exposuresNs"] == [10_000_000, 250_000_000, 2_000_000_000]
    # the HAL verdict override is written because it is not inconclusive
    ov = json.loads(overrides.read_text())
    assert ov["cameras"]["0"]["halHotPixelCorrection"]["verdict"] == "works"
    assert ov["cameras"]["0"]["halHotPixelCorrection"]["source"] == "pc"


def test_hot_pixel_fit_recovers_offset_and_rate(e2e):
    _, out, _ = e2e
    _, hp, _ = calib_store.read_store(out / "0")
    assert float(np.median(hp["offsetDn100"])) == pytest.approx(5.0, rel=0.25)
    assert float(np.median(hp["rateDnPerS100"])) == pytest.approx(8.0, rel=0.1)


def test_three_hot_pixels_are_mapped_but_hal_verdict_is_inconclusive(tmp_path):
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth(hot=hot_list(3)))
    code, out, overrides = run_calibrate(tmp_path, run)
    assert code == 0
    doc = read_doc(out)
    assert doc["hotPixels"]["count"] == 3
    assert doc["halHotPixelCorrection"]["verdict"] == "inconclusive"
    assert not overrides.exists()


def test_failed_sets_are_ignored(tmp_path):
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth())
    manifest = json.loads((run / "calibration_run.json").read_text())
    flats = manifest["steps"]["flatField"]["evidence"]["sets"]
    flats[0]["status"] = "failed"
    flats[0]["folder"] = None
    (run / "calibration_run.json").write_text(json.dumps(manifest))
    code, out, _ = run_calibrate(tmp_path, run)
    assert code == 0
    assert calib_store.validate(out / "0") == []


def test_iso_with_too_few_points_is_skipped(tmp_path):
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth())
    manifest = json.loads((run / "calibration_run.json").read_text())
    synth_calibration.add_constant_flat(run, manifest, iso=800, value=0)
    (run / "calibration_run.json").write_text(json.dumps(manifest))
    code, out, _ = run_calibrate(tmp_path, run)
    assert code == 0
    doc = read_doc(out)
    assert 800 not in [e["iso"] for e in doc["noise"]["isos"]]
    assert any("800" in s["reason"] or "800" in s["item"] for s in doc["skipped"])


def test_no_ladder_means_hot_pixels_skipped(tmp_path):
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth(ladder_exposures_ns=[], hq_suppresses=False))
    code, out, _ = run_calibrate(tmp_path, run)
    assert code == 0
    doc = read_doc(out)
    assert doc["hotPixels"]["status"] == "skipped"
    assert not (out / "0" / "hotpixels.bin").exists()
    assert doc["halHotPixelCorrection"]["verdict"] == "inconclusive"
    assert doc["halHotPixelCorrection"]["reason"] == "no high-quality-mode frames"


def test_exit_1_when_nothing_fits(tmp_path):
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth(frames_per_dark=1, flat_levels=[], ladder_exposures_ns=[]))
    code, out, _ = run_calibrate(tmp_path, run)
    assert code == 1


# ---- deferred findings from earlier tasks ----

def test_gain_map_checked_clamps_a_dead_cell_and_reports_it():
    grid = np.full((48, 64, 4), 100.0)
    grid[10:14, 10:14, 2] = 0.0  # a lone dead cell is repaired by the dust median; a patch survives it
    gains, note = shading.gain_map_checked(grid)
    assert gains is not None and np.all(np.isfinite(gains)) and np.all(gains > 0)
    assert note and "cells" in note and "clamped" in note


def test_gain_map_checked_rejects_when_many_cells_are_dead():
    grid = np.full((48, 64, 4), 100.0)
    grid[:20, :, 1] = -5.0
    gains, note = shading.gain_map_checked(grid)
    assert gains is None and "cells" in note
    grid = np.zeros((48, 64, 4))
    gains, note = shading.gain_map_checked(grid)
    assert gains is None


def test_usable_bins_drops_non_positive_variance_and_counts():
    bins = [noise_fit.Bin(s, v, 10) for s, v in [(0.5, 0.0), (5, 3.0), (50, 8.0), (100, -1.0), (200, 20.0), (400, 41.0)]]
    assert len(noise_fit.usable_bins(bins)) == 4
    assert noise_fit.fit_linear(bins) is not None


def test_signal_range_ignores_negative_signal_bins():
    bins = [noise_fit.Bin(-0.4, 0.5, 10), noise_fit.Bin(5, 3.0, 10), noise_fit.Bin(50, 8.0, 10), noise_fit.Bin(400, 41.0, 10)]
    assert noise_fit.signal_range(bins) == (5.0, 400.0)


def _old_block_stats(planes, blacks, white, block):
    n, h, w = planes.shape
    hb, wb = h // block, w // block
    raw = planes[:, :hb * block, :wb * block].astype(np.float64)
    x = raw - np.asarray(blacks, dtype=np.float64).reshape(-1, 1, 1)
    fm = x.mean(axis=(1, 2))
    x = x - (fm - fm.mean()).reshape(-1, 1, 1)
    mean, var = x.mean(axis=0), x.var(axis=0, ddof=1)
    mb = mean.reshape(hb, block, wb, block).transpose(0, 2, 1, 3)
    vb = var.reshape(hb, block, wb, block).transpose(0, 2, 1, 3)
    return mb.mean(axis=(2, 3)), vb.mean(axis=(2, 3))


def test_block_stats_chunked_matches_reference_and_stays_small():
    rng = np.random.default_rng(0)
    base = 200 + 300 * np.linspace(0, 1, 1024)[None, :] + np.zeros((768, 1))
    planes = np.clip(np.rint(base + rng.normal(size=(8, 768, 1024)) * 5 + np.arange(8).reshape(-1, 1, 1)), 0, 1023).astype(np.uint16)
    blacks = np.full(8, 64.0)
    s, v = noise_fit.block_stats(planes, blacks, 1023, block=32)
    rs, rv = _old_block_stats(planes, blacks, 1023, 32)
    assert s.size == rs.size  # nothing is clipped or hot, so every block is kept in row-major order
    assert np.allclose(s, rs.ravel()) and np.allclose(v, rv.ravel())
    tracemalloc.start()
    noise_fit.block_stats(planes, blacks, 1023, block=32)
    noise_fit.dark_stats(planes, blacks)
    _, peak = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    assert peak < 0.8 * planes.size * 8  # below one float64 copy of the stack (the old code held about four)


# ---- real data ----

@real_data
def test_from_m0_on_pulled_data(tmp_path):
    out = tmp_path / "store"
    code = calibrate.main(["--from-m0", str(PROFILE), "--bursts", str(BURSTS), "--out", str(out),
                           "--overrides", str(tmp_path / "ov.json")])
    assert code == 0
    assert calib_store.validate(out / "0") == []
    doc = read_doc(out)
    isos = {e["iso"]: e for e in doc["noise"]["isos"]}
    assert {1600, 6400, 12800, 25600} <= set(isos)
    assert doc["shading"]["rawShadingApplied"] is False
    assert isos[1600]["halRatio"] == pytest.approx(0.47, abs=0.15)
    assert doc["source"] == "m0-probe-bursts"


@real_data
def test_hal_map_corner_ratios_agree_with_raw_per_position():
    """Guards the Android (R, G_even, G_odd, B) to CFA position mapping for GBRG on real flats."""
    from edgecam_tools import cfa
    profile = json.loads(PROFILE.read_text())
    flat = BURSTS / profile["cameras"]["0"]["tests"]["rawIsClean"]["evidence"]["flatBursts"][0]
    manifest = burst.load_manifest(flat)
    entries = [e for e in manifest["frames"] if e.get("file")]
    frames = np.stack([burst.read_dng(flat / e["file"]) for e in entries[:4]])
    blacks = np.stack([cfa.frame_black(e) for e in entries[:4]])
    raw = shading.corner_to_centre(shading.flat_grid(frames, blacks))
    hal = shading.corner_to_centre(cfa.read_hal_shading(flat / entries[0]["shadingFile"], manifest["cfa"]))
    product = raw * hal
    assert manifest["cfa"] == "GBRG"
    # Corner cells of the 64x48 grid are more extreme than the 512-pixel corner patches (0.25-0.28), so the absolute
    # |r * g - 1| <= 0.35 rule is not what is checked here. A wrong G/R/B mapping would break the agreement between
    # positions: R is the outlier in both maps (raw 0.18, HAL 3.58) and the product must stay equal across positions.
    assert 0.5 < product.mean() < 1.5, (raw, hal, product)
    assert product.max() / product.min() < 1.05, (raw, hal, product)

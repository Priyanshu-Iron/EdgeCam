import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import astro_metrics, bench_astro as ba, colour, synth_sky
from edgecam_tools.synth_calibration import write_dng

HEADER = "elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal"
KOTLIN = pathlib.Path(__file__).parent / "data" / "thermal_kotlin.csv"


def test_star_metrics_binding():
    rng = np.random.default_rng(8)
    xy = np.array([(30 + 45 * i, 30 + 45 * j) for i in range(8) for j in range(5)], dtype=float) + rng.uniform(-5, 5, (40, 2))
    y = 0.02 + rng.normal(0, 0.002, (300, 420)) + synth_sky.render_stars((300, 420), xy, rng.uniform(1, 3, 40), 3.0)
    m = ba.star_metrics(y, (10, 5, 410, 295), 1.25)
    direct = astro_metrics.measure(y[5:295, 10:410], saturation=1.0)
    assert m["count"] == direct["star_count"] >= 39
    assert m["medianFwhmRefPx"] == pytest.approx(direct["median_fwhm_px"] / 1.25, abs=1e-9)
    assert m["skyLevel"] == direct["sky_level"] == pytest.approx(0.02, abs=2e-4)
    assert m["skyNoise"] == direct["sky_noise"] == pytest.approx(0.002, rel=0.05)
    assert m["m6"] is ba.M6_BINDING and hasattr(astro_metrics, m["m6"]["measure"])


def test_star_metrics_empty_sky():
    m = ba.star_metrics(np.full((200, 200), 0.0), (0, 0, 200, 200), 1.0)
    assert m["count"] == 0 and m["medianFwhmRefPx"] is None


def test_output_hot_pixels():
    rng = np.random.default_rng(3)
    linear = np.maximum(0.02 + rng.normal(0, 2 / 255, (512, 512, 3)), 0)
    img = np.asarray(colour.srgb_encode(linear))
    placed = []
    while len(placed) < 37:
        p = rng.integers(5, 507, 2)
        if all(np.abs(p - q).max() >= 5 for q in placed) and not (290 < p[0] < 310 and 290 < p[1] < 310):
            placed.append(p)
            img[p[0], p[1], rng.integers(3)] += 200 / 255
    img = np.minimum(img, 1)
    assert ba.output_hot_pixels(img) == 37
    img[298:302, 298:302] = 0.9
    assert ba.output_hot_pixels(img) == 37
    assert ba.output_hot_pixels(np.stack([ba.median3x3(img[..., c]) for c in range(3)], axis=2)) == 0


def test_median3x3():
    a = np.random.default_rng(0).random((20, 30))
    p = np.pad(a, 1, mode="edge")
    want = np.median([p[i:i + 20, j:j + 30] for i in range(3) for j in range(3)], axis=0)
    assert np.array_equal(ba.median3x3(a), want)


def test_raw_hot_pixels(tmp_path):
    rng = np.random.default_rng(6)
    raw = np.rint(64 + rng.normal(0, 2, (512, 512)))
    hot = rng.permutation(512 * 512)[:25]
    raw.ravel()[hot] += 300
    write_dng(tmp_path / "a.dng", raw)
    assert ba.raw_hot_pixels(tmp_path / "a.dng", "GBRG") == 25


def _csv(path, phases):
    """phases: (seconds, degrees per minute); one row every 10 s, the battery continuing from phase to phase."""
    rows, t, c = [HEADER], 0, 30.0
    for k, (seconds, rate) in enumerate(phases):
        for s in range(0, seconds + 1, 10):
            rows.append(f"{t + s},{k},{min(k, 2)},{0.5 + 0.1 * k:.2f},{c + rate * s / 60:.4f},,{40 + k}.5")
        t += seconds + 1
        c = 30.0
    path.write_text("\n".join(rows) + "\n")
    return path


def test_thermal_csv(tmp_path):
    phases = ba.read_thermal_csv(_csv(tmp_path / "t.csv", [(120, 0.1), (900, 0.2), (900, 0.3), (900, 0.1)]))
    assert [p.phase for p in phases] == [0, 1, 2, 3] and phases[2].t_s[0] == 0
    two, three = ba.thermal_summary(phases[2]), ba.thermal_summary(phases[3])
    assert two["rise"] == pytest.approx(4.5, abs=0.05) and two["atMin"][10] == pytest.approx(33.0, abs=0.05)
    assert three["atMin"][15] == pytest.approx(31.5, abs=0.05)
    assert two["maxStatus"] == 2 and two["minHeadroom"] == pytest.approx(0.7) and two["durationS"] == 900
    assert np.isnan(phases[1].other["hardwareProperties"]).all() and phases[1].other["sysfsThermal"][0] == 41.5
    short = ba.thermal_summary(ba.read_thermal_csv(_csv(tmp_path / "s.csv", [(600, 0.1)]))[0])
    assert short["atMin"][15] is None and short["atMin"][10] == pytest.approx(31.0)


def test_thermal_gaps(tmp_path):
    (tmp_path / "t.csv").write_text(HEADER + "\n0,0,,,30.0,,\n10,0,,,,,\n20,0,,,32.0,,\n30,0,,,,,\n")
    s = ba.thermal_summary(ba.read_thermal_csv(tmp_path / "t.csv")[0], minutes=(0, 10 / 60))
    assert s["atMin"] == {0: 30.0, 10 / 60: pytest.approx(31.0)} and s["maxStatus"] is None and s["minHeadroom"] is None
    (tmp_path / "n.csv").write_text(HEADER + "\n0,0,,,,,\n")
    s = ba.thermal_summary(ba.read_thermal_csv(tmp_path / "n.csv")[0])
    assert s["rise"] is None and s["atMin"][0] is None
    (tmp_path / "bad.csv").write_text("a,b\n1,2\n")
    with pytest.raises(ValueError, match="header"):
        ba.read_thermal_csv(tmp_path / "bad.csv")


@pytest.mark.skipif(not KOTLIN.exists(), reason="thermal_kotlin.csv is written by the Kotlin thermal log (M7 Task 12)")
def test_thermal_kotlin_fixture():
    assert [p.phase for p in ba.read_thermal_csv(KOTLIN)]

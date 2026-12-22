import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from edgecam_tools import bench_charts, bench_patches as bp, colorchecker as cc, colour
from edgecam_tools.bench_image import BenchImage
from edgecam_tools.bench_register import ChartFit
from edgecam_tools.synth_calibration import write_dng
from test_bench_register import wedge_scene

Y_REF = colour.checker_reference_y()
CHECKER_LINEAR = colour.srgb_decode(cc.checker_srgb())  # what render_checker shows, clipped to the sRGB gamut
RENDERED_LAB = colour.linear_to_lab_d50(CHECKER_LINEAR)


def stats(y, index):
    """PatchStats of a grey region given as linear Y."""
    h, w = y.shape
    rgb = np.repeat(y[..., None], 3, axis=2)
    quad = np.array([(-0.5, -0.5), (w - 0.5, -0.5), (w - 0.5, h - 0.5), (-0.5, h - 0.5)])
    return cc.patch_stats(rgb, y, colour.srgb_encode(rgb), quad, index)


def from_linear(rgb):
    """24 noise-free patches with the given linear sRGB means."""
    rgb = np.asarray(rgb, dtype=float)
    return [cc.PatchStats(i, 1000, c, float(c @ colour.SRGB_TO_XYZ[1]), 0.001, False, False) for i, c in enumerate(rgb)]


def test_snr_plain():
    x = np.arange(64)[None, :] / 63 - 0.5
    y = 0.18 * (1 + 0.1 * x) + np.random.default_rng(1).normal(0, 0.009, (64, 64))
    patches = from_linear(CHECKER_LINEAR)
    patches[21] = stats(y, 21)
    assert bp.grey_snr(patches)[3]["snrDb"] == pytest.approx(26.02, abs=0.3)


def _grey_row(curve):
    patches = from_linear(CHECKER_LINEAR)
    for k, i in enumerate(bp.GREY):
        y = Y_REF[i] * (1 + 0.05 * np.random.default_rng(k + 1).normal(size=(64, 64)))
        patches[i] = stats(curve(y), i)
    return {r["patch"]: r for r in bp.grey_snr(patches)}


def test_snr_scene_referred():
    linear, curved = _grey_row(lambda y: y), _grey_row(lambda y: y ** (1 / 2.2))
    assert sorted(linear) == [19, 20, 21, 22, 23, 24]
    assert linear[22]["slope"] == pytest.approx(1, abs=0.01) and linear[22]["snrSDb"] == pytest.approx(26.02, abs=0.3)
    assert curved[22]["snrSDb"] == pytest.approx(linear[22]["snrSDb"], abs=0.3)
    assert abs(curved[22]["snrDb"] - linear[22]["snrDb"]) > 4


def test_crushed():
    patches = from_linear(CHECKER_LINEAR)
    patches[21] = stats(np.full((30, 30), float(colour.srgb_decode(1 / 255))), 21)
    row = bp.grey_snr(patches)[3]
    assert row["patch"] == 22 and row["crushed"] is True and "snrSDb" not in row
    assert "crushed" not in bp.grey_snr(patches)[1]


def test_delta_e_pipeline():
    img, _ = cc.render_checker()
    img = np.clip(img + np.random.default_rng(2).normal(0, 0.005, img.shape), 0, 1).astype(np.float32)
    bench = BenchImage(pathlib.Path("x.png"), img, "srgb", img.shape[1], img.shape[0], {})
    d = bp.delta_e(cc.sample(bench, cc.detect(bench)), "srgb", "exposure", RENDERED_LAB)
    assert d["meanDe"] < 0.3 and len(d["perPatch"]) == 24
    assert d["worstDe"] == max(d["perPatch"]) == d["perPatch"][d["worstPatch"] - 1] and d["meanDc"] <= d["meanDe"]


def test_delta_e_shift():
    ref = np.array(colour.CHECKER_LAB_D50)
    linear = colour.xyz_to_linear(colour.bradford_d50_to_d65(colour.lab_to_xyz(ref + [0, 4, 0])))
    encoded = colour.srgb_encode(np.clip(linear, 0, 1))
    img, _ = cc.render_checker(colours_srgb=encoded)
    bench = BenchImage(pathlib.Path("x.png"), img.astype(np.float32), "srgb", img.shape[1], img.shape[0], {})
    d = bp.delta_e(cc.sample(bench, cc.detect(bench)), "srgb")
    want = colour.ciede2000(ref, colour.linear_to_lab_d50(colour.srgb_decode(encoded))).mean()
    assert want > 1.5 and d["meanDe"] == pytest.approx(want, abs=0.3)


def test_exposure_normalisation():
    dark = from_linear(CHECKER_LINEAR * 0.5)
    assert bp.exposure_scale(dark) == pytest.approx(2, rel=0.01)
    assert bp.delta_e(dark, "srgb", "exposure", RENDERED_LAB)["meanDe"] < 0.3
    assert bp.delta_e(dark, "srgb", "none", RENDERED_LAB)["meanDe"] > 5
    with pytest.raises(ValueError, match="mode"):
        bp.delta_e(dark, "srgb", "other")


def test_white_balanced():
    warm = from_linear(CHECKER_LINEAR * [1.2, 1, 1])
    assert bp.delta_e(warm, "srgb", "whitebalanced", RENDERED_LAB)["meanDe"] < 0.5
    assert bp.delta_e(warm, "srgb", "exposure", RENDERED_LAB)["meanDe"] > 3


def test_brightness():
    scale = 0.11251 / (CHECKER_LINEAR[21] @ colour.SRGB_TO_XYZ[1])
    b = bp.brightness_black(from_linear(CHECKER_LINEAR * scale), "srgb")
    assert b["B"] == pytest.approx(-10.76, abs=0.05) and b["K"] == pytest.approx(0, abs=0.1)


R = 10 ** (-0.1 * np.arange(21))


def _zones(k, noise):
    def zone(lux, seed):
        out = []
        for i, r in enumerate(R):
            y = min(k * 0.9 * r * lux / 64, 1) + np.random.default_rng(seed + i).normal(0, noise, (40, 40))
            out.append(stats(colour.srgb_decode(colour.srgb_encode(y)), i))
        return out
    return bp.dynamic_range(zone(64, 100), zone(1, 200), R, 64, 1)


def test_dynamic_range_unclipped():
    d = _zones(1, 0.002)
    assert d["dr1"] == pytest.approx(8.81, abs=0.15) and d["dr1LowerBound"] is False and d["clippedSteps"] == 0
    assert d["dr10"] == pytest.approx(8.81 - np.log2(10), abs=0.15)


def test_dynamic_range_clipped():
    d = _zones(4, 0.002)
    assert d["dr1"] == pytest.approx(8.82, abs=0.15) and d["clippedSteps"] == 6


def test_dynamic_range_lower_bound():
    d = _zones(1, 0.00001)
    assert d["dr1LowerBound"] is True and d["dr1"] == pytest.approx(12.64, abs=0.01)


def test_dynamic_range_quantised_black():
    """In an 8-bit file the darkest steps sit at one code with no noise at all; that is lost detail, not infinite SNR."""
    def zone(lux, seed):
        out = []
        for i, r in enumerate(R):
            y = np.clip(0.9 * r * lux / 64 + np.random.default_rng(seed + i).normal(0, 0.0001, (40, 40)) - 0.002, 0, 1)
            out.append(stats(colour.srgb_decode(np.rint(colour.srgb_encode(y) * 255) / 255), i))
        return out
    d = bp.dynamic_range(zone(64, 1), zone(1, 50), R, 64, 1)
    assert d["dr1LowerBound"] is False and d["dr1"] < np.log2(0.9 / 0.0015)


def test_clipped_fraction():
    e = np.full((100, 1000, 3), 0.5, dtype=np.float32)
    flat = np.random.default_rng(0).permutation(100_000)[:1234]
    e[flat // 1000, flat % 1000, 1] = np.float32(255) / np.float32(255)
    assert bp.clipped_fraction(e, (0, 0, 1000, 100)) == 0.01234
    inside = int(((flat // 1000 < 50) & (flat % 1000 < 200)).sum())
    assert bp.clipped_fraction(e, (0, 0, 200, 50)) == inside / 10_000
    e[0, 0] = np.float32(254) / np.float32(255)
    assert bp.clipped_fraction(e, (0, 0, 1, 1)) == 1.0


def test_low_percentile():
    y = np.arange(1000.0).reshape(10, 100)
    assert bp.low_percentile_y(y, (0, 0, 100, 10)) == pytest.approx(4.995)
    assert bp.low_percentile_y(y, (0, 5, 100, 10)) > 500


def _wedge_dng(path, factor=1.0):
    sheets = []
    s = 300 / 25.4
    for k in range(2):
        sheet = bench_charts.render_wedge_sheet(300) / 255 * 40000
        for i in range(21):
            x0, x1 = (round((bench_charts.WEDGE_X0_MM + 12 * j) * s) for j in (i, i + 1))
            sheet[round(90 * s):round(120 * s), x0:x1] = 40000 * R[i] * (factor if (k, i) == (1, 7) else 1)
        sheets.append(sheet)
    grey, _ = wedge_scene(sheets=sheets, background=16000.0)
    write_dng(path, np.kron(np.rint(grey), np.ones((2, 2))))
    return path


def test_wedge_reflectance(tmp_path):
    r, warnings = bp.wedge_reflectance(_wedge_dng(tmp_path / "a.dng"))
    assert np.abs(r / R - 1).max() < 0.005 and warnings == []
    r, warnings = bp.wedge_reflectance(_wedge_dng(tmp_path / "b.dng", 1.08))
    assert len(warnings) == 1 and "step 7" in warnings[0] and r[7] == pytest.approx(R[7] * 1.04, rel=0.005)
    write_dng(tmp_path / "c.dng", np.full((400, 600), 1000))
    with pytest.raises(ValueError, match="wedge sheets not found"):
        bp.wedge_reflectance(tmp_path / "c.dng")


def test_wedge_patches():
    s = 3.0
    rgb = np.full((630, 1782, 3), 1.0, dtype=np.float32)
    left = ChartFit(np.array([[s, 0, 0], [0, s, 0.0]]), s, 0.0, 0)
    right = ChartFit(np.array([[s, 0, 891], [0, s, 0.0]]), s, 0.0, 0)
    for x_off, dim in ((0, 1.0), (891, 0.25)):
        for i in range(21):
            x0 = round(x_off + s * (22.5 + 12 * i))
            rgb[270:360, x0:x0 + 36] = colour.srgb_encode(0.9 * R[i] * dim)
    bright, dark = bp.wedge_patches(BenchImage(pathlib.Path("x"), rgb, "srgb", 1782, 630, {}), left, right)
    assert [p.index for p in bright] == list(range(21))
    assert [p.y for p in bright] == pytest.approx(0.9 * R, rel=1e-3) and [p.y for p in dark] == pytest.approx(0.225 * R, rel=1e-3)
    assert bright[0].n > 1000

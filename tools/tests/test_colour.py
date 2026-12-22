import csv
import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import colour

PAIRS = pathlib.Path(__file__).parent / "data" / "ciede2000_pairs.csv"
# Repeated here so an edited CSV cannot go unnoticed.
INLINE = [
    ((50, 2.6772, -79.7751), (50, 0, -82.7485), 2.0425), ((50, 3.1571, -77.2803), (50, 0, -82.7485), 2.8615),
    ((50, 2.8361, -74.0200), (50, 0, -82.7485), 3.4412), ((50, 0, 0), (50, -1, 2), 2.3669),
    ((50, 2.5, 0), (73, 25, -18), 27.1492), ((50, 2.5, 0), (61, -5, 29), 22.8977), ((50, 2.5, 0), (56, -27, -3), 31.9030),
    ((50, 2.5, 0), (58, 24, 15), 19.4535), ((50, 2.5, 0), (50, 3.1736, 0.5854), 1.0000),
    ((60.2574, -34.0099, 36.2677), (60.4626, -34.1751, 39.4387), 1.2644), ((63.0109, -31.0961, -5.8663), (62.8187, -29.7946, -4.0864), 1.2630),
    ((50, 2.49, -0.001), (50, -2.49, 0.0009), 7.1792), ((2.0776, 0.0795, -1.1350), (0.9033, -0.0636, -0.5514), 0.9082),
]


def test_sharma_pairs():
    with open(PAIRS, newline="") as f:
        rows = [[float(v) for v in r.values()] for r in csv.DictReader(f)]
    t = np.array(rows)
    assert t.shape == (34, 7)
    a, b = t[:, :3], t[:, 3:6]
    assert np.abs(colour.ciede2000(a, b) - t[:, 6]).max() <= 1e-4
    assert np.abs(colour.ciede2000(a, b) - colour.ciede2000(b, a)).max() <= 1e-12
    for one, two, want in INLINE:
        assert float(colour.ciede2000(one, two)) == pytest.approx(want, abs=1e-4)
        assert [*one, *two, want] in rows


def test_lab_conversions():
    assert colour.linear_to_lab_d50(colour.srgb_decode([1, 1, 1])) == pytest.approx([100, 0, 0], abs=1e-3)
    assert colour.linear_to_lab_d50(colour.srgb_decode(np.full(3, 118 / 255)))[0] == pytest.approx(49.637, abs=0.01)
    assert colour.linear_to_lab_d50(colour.srgb_decode([1, 0, 0])) == pytest.approx([54.29, 80.81, 69.89], abs=0.02)
    x = np.random.default_rng(3).random((100, 3))
    assert np.abs(colour.lab_to_xyz(colour.xyz_to_lab(x)) - x).max() < 1e-9
    v = np.concatenate([np.linspace(0, 1, 1001), [0.04045, 0.040449, 0.040451]])
    assert np.abs(colour.srgb_encode(colour.srgb_decode(v)) - v).max() < 1e-9
    assert np.abs(colour.xyz_to_linear(colour.linear_to_xyz(x)) - x).max() < 1e-9
    assert np.abs(colour.bradford_d50_to_d65(colour.bradford_d65_to_d50(x)) - x).max() < 1e-9


def test_display_p3():
    assert colour.linear_to_xyz([1, 1, 1], "display-p3") == pytest.approx(colour.linear_to_xyz([1, 1, 1]), abs=1e-6)
    assert colour.linear_to_xyz([1, 0, 0], "display-p3") == pytest.approx([0.4866, 0.2290, 0.0], abs=1e-4)
    with pytest.raises(ValueError, match="rec2020"):
        colour.linear_to_xyz([1, 0, 0], "rec2020")


def test_checker_reference():
    assert len(colour.CHECKER_LAB_D50) == 24 and all(len(p) == 3 for p in colour.CHECKER_LAB_D50)
    assert colour.checker_reference_y()[18:24] == pytest.approx([0.8807, 0.5900, 0.3649, 0.1906, 0.0882, 0.0315], abs=1e-4)
    assert float(colour.ciede2000_chroma((50, 0, 0), (60, 0, 0))) == 0
    assert float(colour.ciede2000_chroma((50, 10, 0), (60, 20, 0))) == pytest.approx(float(colour.ciede2000((50, 10, 0), (50, 20, 0))))

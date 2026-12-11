import copy
import json
import pathlib
import shutil
import struct
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import calib_store  # noqa: E402
import make_calibration_fixture as fixture  # noqa: E402

FIXTURE = pathlib.Path(__file__).resolve().parents[2] / "testdata" / "calibration_v1" / "0"


@pytest.fixture
def store(tmp_path):
    dst = tmp_path / "0"
    shutil.copytree(FIXTURE, dst)
    return dst


def edit_json(store, fn):
    p = store / "calibration.json"
    doc = json.loads(p.read_text(encoding="utf-8"))
    fn(doc)
    p.write_text(json.dumps(doc, indent=2), encoding="utf-8")


def edit_bin(store, name, fn):
    p = store / name
    b = bytearray(p.read_bytes())
    fn(b)
    p.write_bytes(bytes(b))


def problems_for(store, needle):
    probs = calib_store.validate(store)
    assert any(needle in p for p in probs), probs
    return probs


def test_fixture_validates_and_reads_back():
    assert calib_store.validate(FIXTURE) == []
    doc, hot, gains = calib_store.read_store(FIXTURE)
    assert doc["noise"]["isos"][1]["a"][2] == 1.8
    assert [tuple(r) for r in hot.tolist()] == [(5, 7, 10.0, 0.0), (20, 7, 0.0, 40.0), (63, 47, 2.5, 1.5)]
    assert gains.shape == (3, 4, 4)
    assert gains[2, 3, 1] == pytest.approx(1.51)


def test_write_then_read_round_trip(tmp_path):
    doc = fixture.build_doc()
    hot = fixture.build_hot_pixels()[::-1].copy()
    gains = fixture.build_gains()
    calib_store.write_store(tmp_path / "0", doc, hot, gains)
    doc2, hot2, gains2 = calib_store.read_store(tmp_path / "0")
    assert doc2 == doc
    assert hot2.tolist() == fixture.build_hot_pixels().tolist()
    assert np.array_equal(gains2, gains)


def test_write_store_with_no_arrays(tmp_path):
    doc = fixture.build_doc()
    doc["hotPixels"]["status"] = "skipped"
    doc["shading"]["status"] = "skipped"
    calib_store.write_store(tmp_path / "0", doc, None, None)
    d, hot, gains = calib_store.read_store(tmp_path / "0")
    assert hot is None and gains is None
    assert d["hotPixels"]["file"] is None and d["hotPixels"]["count"] == 0
    assert d["shading"]["file"] is None and d["shading"]["gridWidth"] == 0


def test_schema_2_is_refused(store):
    edit_json(store, lambda d: d.update(schemaVersion=2))
    probs = calib_store.validate(store)
    assert len(probs) == 1
    assert "schemaVersion 2 is not supported (expected 1)" in probs[0]
    with pytest.raises(calib_store.StoreError):
        calib_store.read_store(store)


def test_missing_noise_isos(store):
    edit_json(store, lambda d: d["noise"].pop("isos"))
    problems_for(store, "noise.isos")


def test_a_with_three_values(store):
    edit_json(store, lambda d: d["noise"]["isos"][0].update(a=[0.1, 0.2, 0.3]))
    problems_for(store, "noise.isos[0].a")


def test_descending_isos(store):
    edit_json(store, lambda d: d["noise"]["isos"].reverse())
    problems_for(store, "noise.isos")


def test_negative_b(store):
    edit_json(store, lambda d: d["noise"]["isos"][1]["b"].__setitem__(0, -0.1))
    problems_for(store, "noise.isos[1].b")


def test_hotpixels_truncated(store):
    edit_bin(store, "hotpixels.bin", lambda b: b.pop())
    problems_for(store, "hotpixels.bin")
    problems_for(store, 'does not match 12 + 12 * count')


def test_hotpixels_wrong_magic(store):
    edit_bin(store, "hotpixels.bin", lambda b: b.__setitem__(slice(0, 4), b"XXXX"))
    problems_for(store, "hotpixels.bin")
    problems_for(store, 'wrong magic')


def test_hotpixels_count_mismatch(store):
    edit_json(store, lambda d: d["hotPixels"].update(count=2))
    problems_for(store, "hotPixels.count")


def test_hotpixels_unsorted(store):
    def swap(b):
        r0, r1 = bytes(b[12:24]), bytes(b[24:36])
        b[12:24], b[24:36] = r1, r0
    edit_bin(store, "hotpixels.bin", swap)
    problems_for(store, "hotpixels.bin")
    problems_for(store, 'not sorted')


def test_hotpixels_x_out_of_bounds(store):
    edit_bin(store, "hotpixels.bin", lambda b: b.__setitem__(slice(12, 14), struct.pack("<H", 64)))
    problems_for(store, "hotpixels.bin")
    problems_for(store, 'outside')


def test_shading_grid_mismatch(store):
    edit_bin(store, "shading_gain.bin", lambda b: b.__setitem__(slice(8, 12), struct.pack("<I", 5)))
    problems_for(store, "shading_gain.bin")
    problems_for(store, 'does not match shading.gridWidth')


def test_shading_nan_gain(store):
    edit_bin(store, "shading_gain.bin", lambda b: b.__setitem__(slice(16, 20), struct.pack("<f", float("nan"))))
    problems_for(store, "shading_gain.bin")
    problems_for(store, 'not finite')


def test_bad_cfa(store):
    edit_json(store, lambda d: d["sensor"].update(cfa="RGBG"))
    problems_for(store, "sensor.cfa")


def test_unknown_keys_are_ignored(store):
    def add(d):
        d["futureKey"] = 1
        d["noise"]["isos"][0]["futureKey"] = 1
    edit_json(store, add)
    assert calib_store.validate(store) == []


def test_missing_file_is_reported(tmp_path):
    assert any("calibration.json" in p for p in calib_store.validate(tmp_path))


@pytest.mark.parametrize("key,needle", [("hotPixels", "hotPixels.file is null"), ("shading", "shading.file is null")])
def test_measured_with_null_file_is_a_problem_not_a_crash(store, key, needle):
    edit_json(store, lambda d: d[key].update(file=None))
    problems_for(store, needle)
    with pytest.raises(calib_store.StoreError):
        calib_store.read_store(store)


def test_absent_nullable_keys_read_as_null(store):
    def strip(d):
        del d["hotPixels"]["reason"]
        del d["shading"]["reason"]
        del d["halHotPixelCorrection"]["reason"]
        del d["shading"]["iso"]
        del d["shading"]["rawShadingApplied"]
        del d["shading"]["rawCornerToCentre"]
        del d["shading"]["halMapCornerToCentre"]
        for e in d["noise"]["isos"]:
            del e["halRatio"]
    edit_json(store, strip)
    assert calib_store.validate(store) == []


def test_absent_required_key_still_rejected(store):
    edit_json(store, lambda d: d["noise"]["isos"][0].pop("a"))
    assert calib_store.validate(store) != []
    edit_json(store, lambda d: d["hotPixels"].pop("count"))
    assert any("hotPixels.count is missing" in p for p in calib_store.validate(store))


# M1: a file key must be a bare name; no reader may follow it out of the camera folder.
@pytest.mark.parametrize("key,real", [("hotPixels", "hotpixels.bin"), ("shading", "shading_gain.bin")])
@pytest.mark.parametrize("bad", ["../{}", "/abs/{}", "sub/{}", "sub\\{}", ".", ".."])
def test_file_key_must_be_bare_name(store, key, real, bad):
    shutil.copy(store / real, store.parent / real)  # a real file the path would reach
    name = bad.format(real)
    if name.startswith("/abs/"):
        name = str(store.parent / real)
    edit_json(store, lambda d: d[key].update(file=name))
    problems_for(store, f"{key}.file")
    assert any("bare file name" in p for p in calib_store.validate(store))
    with pytest.raises(calib_store.StoreError):
        calib_store.read_store(store)

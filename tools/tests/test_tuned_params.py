"""The rules of tuned_params.json; TunedParamsTest.kt checks the same files and messages."""
import json
import math
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parents[1]))
from edgecam_tools import tuned_params as tp

DATA = Path(__file__).parent / "data" / "tuned"
ROOT = Path(__file__).resolve().parents[2]
NIGHT = json.loads((ROOT / "pipeline/params/night.json").read_text())


@pytest.mark.parametrize("line", (DATA / "refused.txt").read_text().splitlines())
def test_refused(line):
    name, message = line.split("\t")
    with pytest.raises(tp.TunedParamsError) as e:
        tp.load(DATA / name)
    assert str(e.value) == message


@pytest.mark.parametrize("value", [math.nan, math.inf, True, "8", None])
def test_refuses_values_that_are_not_finite_numbers(value):
    with pytest.raises(tp.TunedParamsError, match="merge.temporalStrength is not a finite number"):
        tp.validate({**tp.empty(), "modes": {"hdr": {"merge": {"temporalStrength": value}}}})


@pytest.mark.parametrize("version", [-1, 1.5, True, None, "1"])
def test_refuses_bad_versions(version):
    with pytest.raises(tp.TunedParamsError, match="version is not a non-negative integer"):
        tp.validate({**tp.empty(), "version": version})


def test_overlay_changes_only_the_tuned_keys():
    doc = tp.load(DATA / "valid_v1.json")
    before = json.dumps(NIGHT)
    out = tp.overlay(doc, "night", NIGHT)
    assert json.dumps(NIGHT) == before
    assert out["merge"] == {"temporalStrength": 16.0, "spatialStrength": 1.0}
    assert {k: out["finish"].pop(k) for k in ("sharpenAmount", "sharpenSigma", "shadingStrength")} == {
        "sharpenAmount": 0.3, "sharpenSigma": 1.4, "shadingStrength": 0.8}
    rest = json.loads(before)
    del rest["finish"]["sharpenAmount"]
    del out["merge"]
    assert out == rest


def test_overlay_fixture_for_kotlin_is_current():
    out = tp.overlay(tp.load(DATA / "valid_v1.json"), "night", NIGHT)
    assert json.loads((DATA / "valid_v1_night_overlaid.json").read_text()) == out


def test_overlay_leaves_other_modes_alone():
    params = {"finish": {"sharpenAmount": 0.35}}
    assert tp.overlay(tp.load(DATA / "valid_v1.json"), "superRes2x", params) == params


def test_committed_file_is_valid():
    path = ROOT / "pipeline/params/tuned/tuned_params.json"
    doc = tp.load(path)
    if doc["version"] == 0:
        assert doc == tp.empty()
    assert len(tp.sha256(path)) == 64


def test_write_round_trips(tmp_path):
    doc = tp.load(DATA / "valid_v1.json")
    tp.write(tmp_path / "a.json", doc)
    tp.write(tmp_path / "b.json", tp.load(tmp_path / "a.json"))
    assert (tmp_path / "a.json").read_bytes() == (tmp_path / "b.json").read_bytes()
    assert (tmp_path / "a.json").read_text().endswith("}\n")


def test_write_refuses_an_invalid_document(tmp_path):
    with pytest.raises(tp.TunedParamsError):
        tp.write(tmp_path / "a.json", {**tp.empty(), "schemaVersion": 2})
    assert not (tmp_path / "a.json").exists()

import pathlib
import sys

import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.shift import ois_verdict  # noqa: E402


@pytest.mark.parametrize("args,expected", [
    ((0.3, 0.9, 5), ("works", None)),
    ((0.9, 0.9, 5), ("does_not_work", None)),
    ((0.7, 0.9, 5), ("inconclusive", "slope between thresholds")),
    ((0.3, 0.2, 5), ("inconclusive", "image shift does not track the gyro")),
    ((0.3, 0.9, 1.0), ("inconclusive", "hand motion too small")),
    ((0.8, 0.9, 5), ("does_not_work", None)),
    ((0.6, 0.9, 5), ("inconclusive", "slope between thresholds")),
])
def test_verdict(args, expected):
    assert ois_verdict(*args) == expected


def _profile_with_ois(tmp_path, evidence):
    import json
    path = tmp_path / "device_profile.json"
    path.write_text(json.dumps({
        "buildFingerprint": "fp",
        "cameras": {"0": {"advertised": {"android.sensor.info.pixelArraySize": [4000, 3000]},
                          "tests": {"ois": {"verdict": "inconclusive", "evidence": evidence}}}},
    }))
    return path


def test_empty_ois_on_requested_configuration_is_skipped(tmp_path, monkeypatch, capsys):
    import json
    import ois_check

    calls = []

    def fake_analyse(folders, root, focal, width):
        calls.append(list(folders))
        return {"slope": 0.3, "rSquared": 0.9, "predictedRmsPx": 5.0, "pairs": 87}

    monkeypatch.setattr(ois_check, "analyse_configuration", fake_analyse)
    profile = _profile_with_ois(tmp_path, {
        "default": ["d1", "d2", "d3"], "oisOnRequested": [], "focalLengthPx": 3000.0,
        "oisOnRequestedError": {"code": 5, "message": "request failed"},
    })
    assert ois_check.main([str(profile), str(tmp_path)]) == 0
    assert calls == [["d1", "d2", "d3"]]
    out = capsys.readouterr().out
    assert "oisOnRequested skipped" in out
    assert "request failed" in out
    result = json.loads((tmp_path / "profile_overrides.json").read_text())["cameras"]["0"]["ois"]
    assert result["verdict"] == "works"
    assert result["evidence"]["oisOnRequested"]["skipped"] == "no bursts"
    assert result["evidence"]["oisOnRequested"]["error"] == {"code": 5, "message": "request failed"}
    assert "oisOnRequestedVerdict" not in result.get("configuration", {})


def test_both_configurations_analysed_when_present(tmp_path, monkeypatch):
    import json
    import ois_check

    calls = []
    monkeypatch.setattr(ois_check, "analyse_configuration",
                        lambda folders, *a: calls.append(list(folders)) or {"slope": 0.9, "rSquared": 0.9, "predictedRmsPx": 5.0, "pairs": 87})
    profile = _profile_with_ois(tmp_path, {"default": ["d1"], "oisOnRequested": ["o1"], "focalLengthPx": 3000.0})
    assert ois_check.main([str(profile), str(tmp_path)]) == 0
    assert calls == [["d1"], ["o1"]]
    result = json.loads((tmp_path / "profile_overrides.json").read_text())["cameras"]["0"]["ois"]
    assert result["configuration"]["oisOnRequestedVerdict"] == "does_not_work"

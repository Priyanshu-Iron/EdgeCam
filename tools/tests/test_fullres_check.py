import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import fullres_check  # noqa: E402


def test_missing_result_exits_non_zero(tmp_path, capsys):
    profile = tmp_path / "device_profile.json"
    profile.write_text(json.dumps({"buildFingerprint": "fp", "cameras": {"0": {"tests": {"fullResRaw": {"verdict": "does_not_work"}}}}}))
    assert fullres_check.main([str(profile), str(tmp_path)]) == 1
    assert "fullResRawDetail not in profile" in capsys.readouterr().out
    assert not (tmp_path / "profile_overrides.json").exists()


def test_evidence_without_bursts_is_not_found():
    profile = {"cameras": {"0": {"tests": {"fullResRawDetail": {"evidence": {"fullResBurst": "a"}}}}}}
    assert fullres_check.find_detail(profile) == []

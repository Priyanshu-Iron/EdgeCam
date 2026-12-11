import json

from edgecam_tools.overrides import write_overrides


def test_merge_same_fingerprint(tmp_path):
    p = tmp_path / "profile_overrides.json"
    write_overrides(p, "fp1", "0", {"ois": {"verdict": "works", "evidence": {}}})
    write_overrides(p, "fp1", "0", {"fullResRawDetail": {"verdict": "inconclusive", "reason": "x", "evidence": {}}})
    data = json.loads(p.read_text())
    assert data["buildFingerprint"] == "fp1"
    assert set(data["cameras"]["0"]) == {"ois", "fullResRawDetail"}
    assert data["cameras"]["0"]["ois"]["verdict"] == "works"
    assert data["cameras"]["0"]["ois"]["source"] == "pc"


def test_different_fingerprint_replaces(tmp_path):
    p = tmp_path / "profile_overrides.json"
    write_overrides(p, "fp1", "0", {"ois": {"verdict": "works", "evidence": {}}})
    write_overrides(p, "fp2", "0", {"fullResRawDetail": {"verdict": "works", "evidence": {}}})
    data = json.loads(p.read_text())
    assert data["buildFingerprint"] == "fp2"
    assert set(data["cameras"]["0"]) == {"fullResRawDetail"}

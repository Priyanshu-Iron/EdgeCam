import json
import pathlib
import subprocess
import sys

import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools.synth_burst import write_synthetic_burst  # noqa: E402

SCRIPT = TOOLS / "make_m4_motion_fixture.py"


def _burst(tmp_path):
    folder = write_synthetic_burst(tmp_path / "b", frames=9, width=512, height=384, shifts=[(2 * i, 0) for i in range(9)], seed=3)
    manifest = json.loads((folder / "burst.json").read_text())
    t0 = manifest["frames"][0]["sensorTimestampNs"]
    manifest["gyro"] = [{"timestampNs": t0 - 10_000_000 + k * 5_000_000, "x": 0.01, "y": 0.0, "z": 0.0} for k in range(100)]
    (folder / "burst.json").write_text(json.dumps(manifest))
    return folder


def _run(tmp_path, *extra, env_data=None):
    import os
    env = {**os.environ, "EDGECAM_DATA": str(env_data or tmp_path / "nodata")}
    return subprocess.run([sys.executable, str(SCRIPT), "--out", str(tmp_path / "out"), "--crop", "256x192", "--stride", "4",
                           *extra, str(_burst(tmp_path))], capture_output=True, text=True, env=env)


def test_fixture_from_synthetic_burst(tmp_path):
    r = _run(tmp_path, "--focal-px", "1000")
    assert r.returncode == 0, r.stderr
    fx = json.loads((tmp_path / "out" / "fixture.json").read_text())
    assert fx["focalPx"] == 1000.0 and fx["crop"] == [256, 192] and fx["stride"] == 4
    (b,) = fx["bursts"]
    assert b["name"] == "b" and b["width"] == 256 and b["height"] == 192 and b["black"] == [64.0] * 4
    assert [f["index"] for f in b["frames"]] == [0, 4, 8]
    assert b["frames"][1]["timestampNs"] - b["frames"][0]["timestampNs"] == 4 * 33_333_333
    for f in b["frames"]:
        assert (tmp_path / "out" / "b" / f["file"]).stat().st_size == 256 * 192 * 2
    assert len(b["pairs"]) == 2
    for p in b["pairs"]:
        assert p["measuredPxPerS"] == pytest.approx(60.0, rel=0.1)
        assert p["gyroPxPerS"] == pytest.approx(10.0, abs=1e-6)


def test_focal_from_profile(tmp_path):
    data = tmp_path / "data"
    (data / "profile").mkdir(parents=True)
    (data / "profile" / "device_profile.json").write_text(json.dumps(
        {"cameras": {"1": {"tests": {"ois": {"evidence": {"focalLengthPx": 999.0}}}}, "0": {"tests": {"ois": {"evidence": {"focalLengthPx": 1234.5}}}}}}))
    r = _run(tmp_path, env_data=data)
    assert r.returncode == 0, r.stderr
    assert json.loads((tmp_path / "out" / "fixture.json").read_text())["focalPx"] == 1234.5


def test_no_focal_exits_2(tmp_path):
    assert _run(tmp_path).returncode == 2

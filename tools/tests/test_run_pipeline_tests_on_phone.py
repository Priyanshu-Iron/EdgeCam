"""run_pipeline_tests_on_phone.sh, run against a fake adb over a fake phone folder and a fake pipeline_tests."""
import os
import pathlib
import shutil
import stat
import subprocess
import sys

import pytest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "run_pipeline_tests_on_phone.sh"

FAKE_ADB = r'''#!__PY__
import os, shutil, subprocess, sys
phone = os.environ["FAKE_PHONE"]
with open(os.environ["FAKE_ADB_LOG"], "a") as f:
    f.write(" ".join(sys.argv[1:]) + "\n")
PFX = "/data/local/tmp"
args = sys.argv[1:]
if args[:1] == ["-s"]:
    args = args[2:]
if args[0] == "get-state":
    if os.environ.get("FAKE_NO_DEVICE"):
        sys.stderr.write("error: no devices/emulators found\n")
        sys.exit(1)
    print(os.environ.get("FAKE_STATE", "device"))
    sys.exit(0)
if args[0] == "shell" and os.environ.get("FAKE_SHELL_RAW") is not None:
    sys.stdout.write(os.environ["FAKE_SHELL_RAW"].encode().decode("unicode_escape"))
    sys.exit(0)
if args[0] == "shell":
    cmd = " ".join(args[1:]).replace(PFX, phone)
    sys.exit(subprocess.call(["sh", "-c", cmd]))
if args[0] == "push":
    src, dest = args[1], args[2].replace(PFX, phone)
    if os.path.isdir(src):
        os.makedirs(dest, exist_ok=True)
        shutil.copytree(src, os.path.join(dest, os.path.basename(src.rstrip("/"))), dirs_exist_ok=True)
    else:
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        shutil.copy(src, dest)
    sys.exit(0)
sys.exit("fake adb: unsupported " + " ".join(args))
'''

FAKE_TESTS = '''#!/bin/sh
echo "args: $*"
echo "testdata: $EDGECAM_TESTDATA"
test -f "$EDGECAM_TESTDATA/calibration_v1/0/calibration.json" || { echo "fixture missing"; exit 9; }
exit ${FAKE_TESTS_EXIT:-0}
'''


@pytest.fixture
def rig(tmp_path):
    fakebin = tmp_path / "bin"
    fakebin.mkdir()
    adb = fakebin / "adb"
    adb.write_text(FAKE_ADB.replace("__PY__", sys.executable))
    adb.chmod(adb.stat().st_mode | stat.S_IEXEC)
    build = tmp_path / "build"
    (build / "tests").mkdir(parents=True)
    exe = build / "tests" / "pipeline_tests"
    exe.write_text(FAKE_TESTS)
    phone = tmp_path / "phone"
    phone.mkdir()
    log = tmp_path / "adb.log"
    log.write_text("")
    env = dict(os.environ, PATH=f"{fakebin}{os.pathsep}{os.environ['PATH']}", FAKE_PHONE=str(phone),
               FAKE_ADB_LOG=str(log))

    class Rig:
        pass

    r = Rig()
    r.build, r.phone, r.log, r.env, r.fakebin = build, phone, log, env, fakebin
    r.script_args = lambda *a: subprocess.run(["bash", str(SCRIPT), *a], env=env, capture_output=True, text=True, cwd=ROOT)
    r.run = lambda *a, **extra: subprocess.run(["bash", str(SCRIPT), "--build-dir", str(build), *a],
                                               env={**env, **extra}, capture_output=True, text=True, cwd=ROOT)
    return r


def test_pushes_binary_and_fixture_and_runs_with_filter(rig):
    res = rig.run()
    assert res.returncode == 0, res.stdout + res.stderr
    assert (rig.phone / "edgecam/pipeline_tests").is_file()
    assert (rig.phone / "edgecam/testdata/calibration_v1/0/calibration.json").is_file()
    assert "--gtest_filter=-RealData*:Cli.*" in res.stdout
    assert f"testdata: {rig.phone}/edgecam/testdata" in res.stdout
    assert "EDGECAM_EXIT" not in res.stdout


def test_exit_status_of_the_tests_is_returned(rig):
    res = rig.run(FAKE_TESTS_EXIT="3")
    assert res.returncode == 3


def test_extra_args_reach_the_tests(rig):
    res = rig.run("--gtest_repeat=2")
    assert "--gtest_repeat=2" in res.stdout


def test_missing_binary_is_an_error(rig):
    (rig.build / "tests/pipeline_tests").unlink()
    res = rig.run()
    assert res.returncode == 2
    assert "build the android-arm64 preset" in res.stderr
    assert rig.log.read_text() == ""


def test_no_adb_is_an_error(rig):
    (rig.fakebin / "adb").unlink()
    env = {**rig.env, "PATH": f"{os.path.dirname(shutil.which('bash'))}:/usr/bin:/bin"}
    res = subprocess.run(["bash", str(SCRIPT), "--build-dir", str(rig.build)], env=env, capture_output=True,
                         text=True, cwd=ROOT)
    assert res.returncode == 3
    assert "adb not on PATH" in res.stderr


def test_marker_exit_status_is_what_the_script_returns(rig):
    # adb shell itself exits 0, the marker says 3.
    res = rig.run(FAKE_SHELL_RAW="some output\\n\\nEDGECAM_EXIT=3\\n")
    assert res.returncode == 3
    assert "some output" in res.stdout and "EDGECAM_EXIT" not in res.stdout


def test_crlf_output_is_handled(rig):
    res = rig.run(FAKE_SHELL_RAW="ok\\r\\n\\r\\nEDGECAM_EXIT=5\\r\\n")
    assert res.returncode == 5
    assert "\r" not in res.stdout


def test_missing_marker_is_exit_4(rig):
    res = rig.run(FAKE_SHELL_RAW="crashed\\n")
    assert res.returncode == 4
    assert "no exit status" in res.stderr


def test_empty_output_with_marker_does_not_die(rig):
    res = rig.run(FAKE_SHELL_RAW="EDGECAM_EXIT=0\\n")
    assert res.returncode == 0


def test_gtest_filter_override_is_rejected(rig):
    for arg in ("--gtest_filter=*", "--gtest_filter"):
        res = rig.run(arg)
        assert res.returncode == 2
        assert "gtest_filter" in res.stderr
    assert rig.log.read_text() == ""


def test_extra_args_are_quoted_for_the_remote_shell(rig):
    marker = rig.phone / "injected"
    res = rig.run(f"--gtest_repeat=1; touch {marker}", "it's")
    assert res.returncode == 0, res.stdout + res.stderr
    assert not marker.exists()
    assert "args: --gtest_filter=-RealData*:Cli.* --gtest_repeat=1; touch" in res.stdout
    assert "it's" in res.stdout


def test_no_device_is_exit_3_before_any_push(rig):
    res = rig.run(FAKE_NO_DEVICE="1")
    assert res.returncode == 3
    assert "no usable device" in res.stderr
    assert "push" not in rig.log.read_text()


def test_device_in_other_state_is_exit_3(rig):
    res = rig.run(FAKE_STATE="offline")
    assert res.returncode == 3


def test_serial_is_passed_to_adb(rig):
    res = rig.run("-s", "ABC123")
    assert res.returncode == 0, res.stdout + res.stderr
    assert (rig.phone / "edgecam/pipeline_tests").is_file()
    log = rig.log.read_text().splitlines()
    assert log and all(ln.startswith("-s ABC123 ") for ln in log)


def test_script_is_executable():
    assert os.access(SCRIPT, os.X_OK)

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
    assert res.returncode == 2
    assert "adb not on PATH" in res.stderr

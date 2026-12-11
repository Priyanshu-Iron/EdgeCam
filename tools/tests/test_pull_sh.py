"""pull.sh calibration options, run against a fake adb (a Python script over a fake phone folder)."""
import json
import os
import pathlib
import shutil
import stat
import subprocess
import sys

import pytest

ROOT = pathlib.Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "testdata" / "calibration_v1" / "0"
PHONE_FILES = "/sdcard/Android/data/com.edgecam.app/files"

FAKE_ADB = r'''#!__PY__
import os, shutil, subprocess, sys
phone = os.environ["FAKE_PHONE"]
root = os.path.join(phone, "files")
with open(os.environ["FAKE_ADB_LOG"], "a") as f:
    f.write(" ".join(sys.argv[1:]) + "\n")
PFX = "__PFX__"

def local(p):
    return root + p[len(PFX):] if p.startswith(PFX) else p

args = sys.argv[1:]
if os.environ.get("FAKE_ADB_FAIL"):
    sys.stderr.write("adb: device offline\n")
    sys.exit(1)
if args[0] == "shell":
    cmd = " ".join(args[1:]).replace(PFX, root)
    RUNAS = "run-as com.edgecam.app "
    if cmd.startswith(RUNAS):  # run-as: the app's folder is the working directory, so files/... is relative
        cmd = cmd[len(RUNAS):]
        os.chdir(phone)
    if sys.platform == "darwin":
        cmd = cmd.replace("stat -c %s", "stat -f %z")
    sys.exit(subprocess.call(["sh", "-c", cmd]))
if args[0] == "exec-out":
    cmd = " ".join(args[1:])
    RUNAS = "run-as com.edgecam.app "
    if not cmd.startswith(RUNAS):
        sys.exit("fake adb: exec-out only supports run-as")
    res = subprocess.run(["sh", "-c", cmd[len(RUNAS):]], cwd=phone, capture_output=True)
    sys.stdout.buffer.write(res.stdout[:3] if os.environ.get("FAKE_EXEC_TRUNC") else res.stdout)
    sys.exit(0)  # like the worry about exec-out: a failure on the phone does not come back as an exit status
if args[0] == "pull":
    src, dest = local(args[1]), args[2]
    if os.path.isfile(src):  # a single file: the destination is the new file's path, as with the real adb
        shutil.copy(src, dest if not os.path.isdir(dest) else os.path.join(dest, os.path.basename(src)))
        sys.exit(0)
    os.makedirs(dest, exist_ok=True)
    skip = os.environ.get("FAKE_PULL_SKIP")
    ignore = shutil.ignore_patterns(skip) if skip else None
    out = os.path.join(dest, os.path.basename(src.rstrip("/")))
    if os.environ.get("FAKE_PULL_FAIL"):
        os.makedirs(out, exist_ok=True)  # a partial copy, then the transfer dies
        sys.stderr.write("adb: error: connection reset\n")
        sys.exit(1)
    shutil.copytree(src, out, ignore=ignore)
    sys.exit(0)
if args[0] == "push":
    src, dest = args[1], local(args[2])
    os.makedirs(dest, exist_ok=True)
    if src.endswith("/."):
        shutil.copytree(src[:-2], dest, dirs_exist_ok=True)
    else:
        shutil.copy(src, dest)
    sys.exit(0)
sys.exit("fake adb: unsupported " + " ".join(args))
'''


@pytest.fixture
def rig(tmp_path):
    fakebin = tmp_path / "bin"
    fakebin.mkdir()
    adb = fakebin / "adb"
    adb.write_text(FAKE_ADB.replace("__PY__", sys.executable).replace("__PFX__", PHONE_FILES))
    adb.chmod(adb.stat().st_mode | stat.S_IEXEC)
    py = fakebin / "python"  # a wrapper, not a symlink, so a venv interpreter keeps its site-packages
    py.write_text(f'#!/bin/sh\nexec "{sys.executable}" "$@"\n')
    py.chmod(py.stat().st_mode | stat.S_IEXEC)
    phone = tmp_path / "phone"
    (phone / "files").mkdir(parents=True)
    data = tmp_path / "data"
    data.mkdir()
    log = tmp_path / "adb.log"
    log.write_text("")
    env = dict(os.environ, PATH=f"{fakebin}{os.pathsep}{os.environ['PATH']}", EDGECAM_DATA=str(data),
               FAKE_PHONE=str(phone), FAKE_ADB_LOG=str(log))

    class Rig:
        pass

    r = Rig()
    r.phone, r.data, r.log, r.env = phone / "files", data, log, env
    r.run = lambda *a: subprocess.run(["bash", str(ROOT / "tools" / "pull.sh"), *a], env=env, capture_output=True,
                                      text=True, cwd=ROOT)
    r.run_env = lambda extra, *a: subprocess.run(["bash", str(ROOT / "tools" / "pull.sh"), *a], env={**env, **extra},
                                                  capture_output=True, text=True, cwd=ROOT)
    r.adb_calls = lambda verb: [ln for ln in log.read_text().splitlines() if ln.startswith(verb + " ")]
    return r


def make_run(base, run_id, files):
    d = base / "calibration" / "runs" / run_id
    for name, size in files.items():
        p = d / name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b"x" * size)
    return d


def test_calibration_runs_copies_new_and_skips_present(rig):
    make_run(rig.phone, "run-a", {"calibration_run.json": 10, "bursts/b1/f.raw": 100})
    make_run(rig.phone, "run-b", {"calibration_run.json": 10})
    make_run(rig.data, "run-c", {"calibration_run.json": 10})
    make_run(rig.phone, "run-c", {"calibration_run.json": 10})
    res = rig.run("--calibration-runs")
    assert res.returncode == 0, res.stderr
    assert (rig.data / "calibration/runs/run-a/bursts/b1/f.raw").stat().st_size == 100
    assert (rig.data / "calibration/runs/run-b/calibration_run.json").is_file()
    assert "skip run-c (present)" in res.stdout
    assert len(rig.adb_calls("pull")) == 2


def test_present_run_with_other_size_is_pulled_again(rig):
    # I3: a stale or half-pulled local copy (here: a later set and a longer manifest on the phone) is refreshed.
    make_run(rig.phone, "run-x", {"calibration_run.json": 20, "bursts/b1/f.dng": 50, "bursts/b2/f.dng": 50})
    make_run(rig.data, "run-x", {"calibration_run.json": 10, "bursts/b1/f.dng": 50})
    res = rig.run("--calibration-runs")
    assert res.returncode == 0, res.stderr
    assert "refresh run-x (phone 3 files 120 bytes, local 2 files 60 bytes)" in res.stdout
    local = rig.data / "calibration/runs/run-x"
    assert (local / "calibration_run.json").stat().st_size == 20
    assert (local / "bursts/b2/f.dng").is_file()
    assert len(rig.adb_calls("pull")) == 1
    assert not any(p.name.startswith(".") for p in (rig.data / "calibration/runs").iterdir())


def test_present_run_with_same_count_other_bytes_is_pulled_again(rig):
    make_run(rig.phone, "run-x", {"a": 5, "b": 5})
    make_run(rig.data, "run-x", {"a": 5, "b": 4})
    res = rig.run("--calibration-runs")
    assert res.returncode == 0, res.stderr
    assert "refresh run-x" in res.stdout
    assert (rig.data / "calibration/runs/run-x/b").stat().st_size == 5


def test_present_run_with_same_count_and_bytes_is_skipped(rig):
    make_run(rig.phone, "run-x", {"a": 5, "b": 5})
    make_run(rig.data, "run-x", {"a": 5, "b": 5})
    res = rig.run("--calibration-runs")
    assert "skip run-x (present)" in res.stdout
    assert rig.adb_calls("pull") == []


def test_failed_refresh_leaves_the_local_copy(rig):
    make_run(rig.phone, "run-x", {"a": 5, "b": 5})
    make_run(rig.data, "run-x", {"a": 5})
    res = rig.run_env({"FAKE_PULL_FAIL": "1"}, "--calibration-runs")
    assert res.returncode != 0
    local = rig.data / "calibration/runs/run-x"
    assert sorted(p.name for p in local.iterdir()) == ["a"]


def test_delete_pulled_runs_after_refresh(rig):
    make_run(rig.phone, "run-ok", {"calibration_run.json": 10, "bursts/f.raw": 50})
    make_run(rig.phone, "run-bad", {"calibration_run.json": 10, "bursts/f.raw": 50})
    make_run(rig.data, "run-bad", {"calibration_run.json": 10, "bursts/f.raw": 49})  # already local, differs
    res = rig.run("--calibration-runs", "--delete-pulled-runs")
    assert res.returncode == 0, res.stderr
    assert "refresh run-bad" in res.stdout
    assert not (rig.phone / "calibration/runs/run-ok").exists()
    assert not (rig.phone / "calibration/runs/run-bad").exists()
    assert "deleted run-ok" in res.stdout and "deleted run-bad" in res.stdout


def test_delete_pulled_runs_keeps_a_run_whose_pull_came_up_short(rig):
    make_run(rig.phone, "run-x", {"a": 5, "b": 5})
    res = rig.run_env({"FAKE_PULL_SKIP": "b"}, "--calibration-runs", "--delete-pulled-runs")
    assert res.returncode == 0, res.stderr
    assert "kept run-x: size differs (phone 2 files 10 bytes, local 1 files 5 bytes)" in res.stdout
    assert (rig.phone / "calibration/runs/run-x").exists()


def test_delete_requires_calibration_runs(rig):
    res = rig.run("--delete-pulled-runs")
    assert res.returncode == 2


def test_push_calibration_pushes_three_files(rig):
    res = rig.run("--push-calibration", str(FIXTURE))
    assert res.returncode == 0, res.stderr
    pushed = sorted(p.name for p in (rig.phone / "calibration/incoming/0").iterdir())
    assert pushed == ["calibration.json", "hotpixels.bin", "shading_gain.bin"]
    assert len(rig.adb_calls("push")) == 1


def test_push_calibration_rejects_schema_2(rig, tmp_path):
    bad = tmp_path / "bad" / "0"
    shutil.copytree(FIXTURE, bad)
    doc = json.loads((bad / "calibration.json").read_text())
    doc["schemaVersion"] = 2
    (bad / "calibration.json").write_text(json.dumps(doc))
    res = rig.run("--push-calibration", str(bad))
    assert res.returncode == 2
    assert "schemaVersion 2 is not supported" in res.stdout + res.stderr
    assert rig.adb_calls("push") == []


def test_pull_calibration_copies_store(rig):
    store = rig.phone / "calibration/store/0"
    store.mkdir(parents=True)
    (store / "calibration.json").write_text("{}")
    res = rig.run("--pull-calibration")
    assert res.returncode == 0, res.stderr
    assert (rig.data / "calibration/phone-store/0/calibration.json").is_file()


def test_nothing_to_do_mentions_new_flags(rig):
    res = rig.run()
    assert res.returncode == 2
    assert "--calibration-runs" in res.stderr and "--pull-calibration" in res.stderr


def test_adb_failure_listing_runs_is_an_error(rig):
    rig.env["FAKE_ADB_FAIL"] = "1"
    res = rig.run("--calibration-runs")
    assert res.returncode != 0


def test_pull_calibration_failure_leaves_no_temp_dir(rig, tmp_path):
    tmpdir = tmp_path / "tmpdir"
    tmpdir.mkdir()
    rig.env["TMPDIR"] = str(tmpdir)
    res = rig.run("--pull-calibration")  # no store on the fake phone, so the pull fails
    assert res.returncode != 0
    assert list(tmpdir.iterdir()) == []


def test_jobs_copies_new_and_skips_present(rig):
    jobs = rig.phone / "jobs"
    jobs.mkdir()
    for n in ("a", "b", "c"):
        (jobs / f"{n}.json").write_text(n)
    (jobs / "notes.txt").write_text("ignored")
    (rig.data / "jobs").mkdir()
    (rig.data / "jobs" / "b.json").write_text('{"state": "done", "local": 1}')
    res = rig.run("--jobs")
    assert res.returncode == 0, res.stderr
    assert sorted(p.name for p in (rig.data / "jobs").iterdir()) == ["a.json", "b.json", "c.json"]
    assert '"local"' in (rig.data / "jobs" / "b.json").read_text()
    assert "skip b.json (present)" in res.stdout
    assert len(rig.adb_calls("pull")) == 2


def test_photos_pulls_the_folder(rig):
    # The fake adb maps only the app files prefix; /sdcard/Pictures is used as given, so point it at a local copy.
    pics = rig.phone.parent / "Pictures" / "EdgeCam"
    pics.mkdir(parents=True)
    (pics / "x.jpg").write_bytes(b"jpg")
    res = rig.run_env({"EDGECAM_PICTURES": str(pics)}, "--photos")
    assert res.returncode == 0, res.stderr
    assert (rig.data / "photos" / "EdgeCam" / "x.jpg").read_bytes() == b"jpg"
    assert any(c.split()[1] == str(pics) for c in rig.adb_calls("pull"))


def test_jobs_refreshes_non_terminal_local_record(rig):
    jobs = rig.phone / "jobs"
    jobs.mkdir()
    (jobs / "a.json").write_text('{"state": "done", "v": 2}')
    (jobs / "b.json").write_text('{"state": "done", "v": 2}')
    (jobs / "c.json").write_text('{"state": "failed"}')
    (rig.data / "jobs").mkdir()
    (rig.data / "jobs" / "a.json").write_text('{"state": "running"}')  # stale: pulled while running
    (rig.data / "jobs" / "b.json").write_text('{"state": "done", "v": 1}')  # terminal: kept as is
    (rig.data / "jobs" / "c.json").write_text("not json")  # unreadable: pulled again
    (rig.data / "jobs" / ".a.json.partial").write_text("old partial")
    res = rig.run("--jobs")
    assert res.returncode == 0, res.stderr
    assert '"v": 2' in (rig.data / "jobs" / "a.json").read_text()
    assert '"v": 1' in (rig.data / "jobs" / "b.json").read_text()
    assert '"failed"' in (rig.data / "jobs" / "c.json").read_text()
    assert "refresh a.json" in res.stdout and "skip b.json (present)" in res.stdout
    assert sorted(p.name for p in (rig.data / "jobs").iterdir()) == ["a.json", "b.json", "c.json"]


@pytest.fixture
def runas_rig(rig, tmp_path):
    tools = tmp_path / "tools_copy"
    tools.mkdir()
    shutil.copy(ROOT / "tools" / "pull.sh", tools / "pull.sh")
    (tools / "env.sh").write_text("# ADB_FILES_ACCESS: run-as\n")
    (rig.phone / "jobs").mkdir()
    (rig.phone / "jobs" / "a.json").write_text('{"state": "done", "x": "0123456789"}')
    rig.run_runas = lambda extra=None: subprocess.run(["bash", str(tools / "pull.sh"), "--jobs"],
                                                      env={**rig.env, **(extra or {})}, capture_output=True, text=True)
    return rig


def test_jobs_run_as_pulls_through_exec_out(runas_rig):
    res = runas_rig.run_runas()
    assert res.returncode == 0, res.stderr
    assert json.loads((runas_rig.data / "jobs" / "a.json").read_text())["x"] == "0123456789"
    assert runas_rig.adb_calls("exec-out")


def test_jobs_run_as_truncated_transfer_is_not_kept(runas_rig):
    res = runas_rig.run_runas({"FAKE_EXEC_TRUNC": "1"})
    assert res.returncode != 0
    assert "pull of a.json failed" in res.stderr
    assert list((runas_rig.data / "jobs").iterdir()) == []

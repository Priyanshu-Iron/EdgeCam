import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]


def check(tmp_path, name, content):
    subprocess.run(["git", "init", "-q", str(tmp_path)], check=True)
    (tmp_path / name).write_text(content)
    subprocess.run(["git", "-C", str(tmp_path), "add", "-f", name], check=True)
    return subprocess.run([sys.executable, str(ROOT / "tools/check_no_secrets.py"), "--repo", str(tmp_path)],
                          capture_output=True, text=True)


@pytest.mark.parametrize("name,content", [
    ("release.p12", "x"), ("x.jks", "x"), ("keystore.properties", "storePassword=\n"),
    ("notes.txt", "a\nstorePassword=abc\n"), ("build.gradle.kts", '  storePassword = "abc"\n'), ("k.txt", "-----BEGIN PRIVATE KEY-----\n"),
])
def test_offenders(tmp_path, name, content):
    r = check(tmp_path, name, content)
    assert r.returncode == 1 and name in r.stdout and "abc" not in r.stdout


def test_empty_example_passes(tmp_path):
    assert check(tmp_path, "keystore.properties.example", "storePassword=\nkeyPassword=\n").returncode == 0


def test_variables_in_build_scripts_pass(tmp_path):
    assert check(tmp_path, "build.gradle.kts", "storePassword = key.storePassword\n").returncode == 0


def test_real_repo():
    r = subprocess.run([sys.executable, str(ROOT / "tools/check_no_secrets.py")], capture_output=True, text=True)
    assert r.returncode == 0, r.stdout
    ignored = lambda p: subprocess.run(["git", "-C", str(ROOT), "check-ignore", "-q", p]).returncode == 0
    assert all(map(ignored, ["keystore.properties", "release.p12", "a.jks", "a.keystore", "dist/x.apk"]))
    assert not ignored("keystore.properties.example")

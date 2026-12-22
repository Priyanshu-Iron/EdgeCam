import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import apk_audit
from bump_version import bump
from edgecam_tools.release import changelog_section, parse_version

LIB = "lib/arm64-v8a/libedgecam_jni.so"
GOOD = {"native_libs": [LIB], "abis": ["arm64-v8a"], "debuggable": False, "version_name": "1.0.0", "version_code": 10000,
        "signer_sha256": "a" * 64, "signer_is_debug": False}


@pytest.mark.parametrize("change,finding", [
    ({}, None), ({"abis": ["arm64-v8a", "x86"]}, "other ABI"), ({"native_libs": []}, "missing"),
    ({"debuggable": True}, "debuggable"), ({"version_code": 9}, "version"), ({"signer_is_debug": True}, "debug key"),
    ({"signer_sha256": None}, "certificate"),
])
def test_audit(change, finding):
    found = apk_audit.audit({**GOOD, **change}, ("1.0.0", 10000), expect_signed=True)
    assert found == [] if finding is None else len(found) == 1 and finding in found[0]


def test_parsers():
    b = apk_audit.parse_badging("package: name='com.edgecam.app' versionCode='10000' versionName='1.0.0'\napplication-debuggable")
    assert (b["version_name"], b["version_code"], b["debuggable"]) == ("1.0.0", 10000, True)
    s = apk_audit.parse_signer("Signer #1 certificate DN: C=US, O=Android, CN=Android Debug\nSigner #1 certificate SHA-256 digest: " + "0" * 64)
    assert s == {"signer_sha256": "0" * 64, "signer_is_debug": True}
    assert apk_audit.native_libs(["classes.dex", LIB, "assets/lib/x.so"]) == [LIB]


def test_bump():
    assert [bump("1.2.3", p) for p in ("major", "minor", "patch")] == [("2.0.0", 20000), ("1.3.0", 10300), ("1.2.4", 10204)]
    with pytest.raises(ValueError):
        bump("1.0.99", "patch")


def test_changelog():
    text = "# Log\n\n## 1.1.0\n\n## 1.0.0\n\n- first\n"
    assert (changelog_section(text, "1.0.0"), changelog_section(text, "1.1.0"), changelog_section(text, "9.9.9")) == ("- first", "", "")
    assert changelog_section((ROOT / "CHANGELOG.md").read_text(), parse_version(ROOT / "version.properties")[0])


@pytest.fixture
def repo(tmp_path):
    (tmp_path / "tools/edgecam_tools").mkdir(parents=True)
    for f in ("tools/release.sh", "tools/edgecam_tools/__init__.py", "tools/edgecam_tools/release.py"):
        shutil.copy(ROOT / f, tmp_path / f)
    (tmp_path / "version.properties").write_text("VERSION_NAME=1.0.0\nVERSION_CODE=10000\n")
    (tmp_path / "CHANGELOG.md").write_text("# Log\n\n## 1.0.0\n\n- first\n")
    git = lambda *a: subprocess.run(["git", "-C", str(tmp_path), "-c", "user.name=t", "-c", "user.email=t@example.com", *a], check=True, capture_output=True)
    git("init", "-q", "-b", "main"); git("add", "."); git("commit", "-qm", "x")

    def run(*args):
        r = subprocess.run(["bash", "tools/release.sh", *args], cwd=tmp_path, capture_output=True, text=True,
                           env={**os.environ, "EDGECAM_RELEASE_DRYRUN": "1", "PYTHONDONTWRITEBYTECODE": "1"})
        return r.returncode, r.stdout + r.stderr
    return tmp_path, git, run


def test_release_guards(repo):
    path, git, run = repo
    assert run() == (0, "would build v1.0.0 (publish=0)\n")
    (path / "CHANGELOG.md").write_text("# Log\n")
    assert run()[0] == 2 and "uncommitted" in run()[1]
    git("commit", "-qam", "y")
    assert "no notes" in run()[1]
    git("tag", "v1.0.0")
    assert run()[0] == 2 and "tag exists" in run()[1]

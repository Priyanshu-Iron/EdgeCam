import os
import shutil
import stat
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
PASSWORD = "throwaway-test-pw"
pytestmark = pytest.mark.skipif(not shutil.which("keytool"), reason="keytool not on PATH")


@pytest.fixture
def run(tmp_path):
    repo, home = tmp_path / "repo", tmp_path / "home"
    (repo / "tools").mkdir(parents=True)
    home.mkdir()
    shutil.copy(ROOT / "tools/make-keystore.sh", repo / "tools")
    shutil.copy(ROOT / ".gitignore", repo)
    subprocess.run(["git", "init", "-q", str(repo)], check=True)

    def go(*args, password=PASSWORD):
        (tmp_path / "pw").write_text(password)
        env = {**os.environ, "HOME": str(home), "EDGECAM_KS_PASSWORD_FILE": str(tmp_path / "pw")}
        r = subprocess.run(["bash", str(repo / "tools/make-keystore.sh"), *args], env=env, capture_output=True, text=True, cwd=repo)
        r.text = r.stdout + r.stderr
        return r
    go.repo, go.key, go.pw = repo, home / ".edgecam/release.p12", tmp_path / "pw"
    return go


def test_creates_key_and_properties(run):
    r = run("--write-properties")
    assert r.returncode == 0, r.text
    assert r.text.count("BACK UP") == 2 and PASSWORD not in r.text
    listing = subprocess.run(["keytool", "-list", "-v", "-keystore", str(run.key), "-storepass:file", str(run.pw)],
                             capture_output=True, text=True).stdout
    assert "edgecam" in listing and "PrivateKeyEntry" in listing and "4096" in listing
    props = run.repo / "keystore.properties"
    assert [stat.S_IMODE(p.stat().st_mode) for p in (run.key, props)] == [0o600, 0o600]
    assert len(props.read_text().splitlines()) == 4
    assert subprocess.run(["git", "-C", str(run.repo), "check-ignore", "-q", props.name]).returncode == 0
    before = run.key.read_bytes()
    assert run().returncode == 2 and run.key.read_bytes() == before


@pytest.mark.parametrize("args,password,why", [
    (["--out", "key.p12"], PASSWORD, "inside the repository"),
    (["--out", "new/deep/key.p12"], PASSWORD, "inside the repository"),
    ([], "short", "8 characters"),
    ([], "back\\slash-pw", "backslash"),
])
def test_refusals(run, args, password, why):
    r = run(*args, password=password)
    assert r.returncode == 2 and why in r.text
    assert not run.key.exists() and not list(run.repo.rglob("*.p12"))


def test_powershell_structure():
    text = (ROOT / "tools/make-keystore.ps1").read_text()
    for part in ("-storetype PKCS12", "BACK UP", "inside the repository", "-AsSecureString", "-storepass:file"):
        assert part in text
    assert "-storepass " not in text

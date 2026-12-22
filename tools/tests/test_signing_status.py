import os
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
pytestmark = [pytest.mark.gradle, pytest.mark.skipif(
    os.environ.get("EDGECAM_SKIP_GRADLE") == "1" or not shutil.which("keytool"), reason="needs Gradle and keytool")]


@pytest.fixture(scope="module")
def store(tmp_path_factory):
    path = tmp_path_factory.mktemp("ks") / "test.p12"
    subprocess.run(["keytool", "-genkeypair", "-storetype", "PKCS12", "-keystore", str(path), "-alias", "testkey",
                    "-keyalg", "RSA", "-dname", "CN=Test", "-storepass", "testpass"], check=True, capture_output=True)
    return path


def status(tmp_path, props=None, **env):
    file = tmp_path / "keystore.properties"
    if props is not None:
        file.write_text("\n".join(f"{k}={v}" for k, v in props.items()))
    clean = {k: v for k, v in os.environ.items() if not k.startswith("EDGECAM_KEY")}
    r = subprocess.run(["./gradlew", "-q", "--offline", ":app:signingStatus", f"-Pedgecam.keystoreProperties={file}"],
                       cwd=ROOT, env={**clean, **env}, capture_output=True, text=True)
    out = r.stdout + r.stderr
    assert "testpass" not in out
    return r.returncode, out


def full(store, **changes):
    return {"storeFile": store, "storePassword": "testpass", "keyAlias": "testkey", "keyPassword": "testpass", **changes}


def test_sources(tmp_path, store):
    assert "SIGNING=debug-fallback reason=no keystore configured" in status(tmp_path)[1]
    assert "SIGNING=release source=file alias=testkey" in status(tmp_path, full(store))[1]
    env = {"EDGECAM_KEYSTORE": str(store), "EDGECAM_KEYSTORE_PASSWORD": "testpass", "EDGECAM_KEY_ALIAS": "envkey"}
    assert "SIGNING=release source=env alias=envkey" in status(tmp_path, full(store), **env)[1]


def test_partial_configuration_is_an_error(tmp_path, store):
    for props, env, why in [
        (full("/nonexistent/k.p12"), {}, "storeFile not found"),
        (full(store, storePassword=""), {}, "storePassword"),
        (None, {"EDGECAM_KEYSTORE": str(store)}, "incomplete environment configuration"),
    ]:
        code, out = status(tmp_path, props, **env)
        assert code != 0 and "SIGNING=error" in out and why in out

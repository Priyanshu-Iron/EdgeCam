"""Cross-reader agreement: Python, Kotlin and C++ calibration store readers on the same folders."""
import json
import os
import pathlib
import shutil
import subprocess
import sys

import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import calib_store  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "testdata" / "calibration_v1" / "0"
DATA = pathlib.Path(os.environ.get("EDGECAM_DATA", pathlib.Path.home() / "EdgeCamData"))
PROVISIONAL = DATA / "calibration" / "provisional" / "0"


def _run(cmd, cwd, env):
    r = subprocess.run(cmd, cwd=cwd, env=env, capture_output=True, text=True)
    assert r.returncode == 0, f"{' '.join(cmd)} failed:\n{r.stdout[-3000:]}\n{r.stderr[-1500:]}"
    return r.stdout



@pytest.fixture(scope="module")
def tooling():
    if shutil.which("cmake") is None or shutil.which("ctest") is None:
        pytest.skip("cmake/ctest not on PATH (source tools/env.sh)")
    gradlew = ROOT / "gradlew"
    if not gradlew.is_file():
        pytest.skip("gradlew not found")
    pipe = ROOT / "pipeline"
    base = dict(os.environ)
    _run(["cmake", "--preset", "host"], pipe, base)
    _run(["cmake", "--build", "--preset", "host"], pipe, base)
    return pipe, gradlew


def _stores(tmp_path):
    stores = {"fixture": FIXTURE}
    if (PROVISIONAL / "calibration.json").is_file():
        stores["provisional"] = PROVISIONAL
        nohal = tmp_path / "provisional_no_halratio"
        shutil.copytree(PROVISIONAL, nohal)
    else:
        nohal = tmp_path / "fixture_no_halratio"
        shutil.copytree(FIXTURE, nohal)
    p = nohal / "calibration.json"
    doc = json.loads(p.read_text(encoding="utf-8"))
    for e in doc["noise"]["isos"]:
        e.pop("halRatio", None)
    p.write_text(json.dumps(doc, indent=2), encoding="utf-8")
    stores["no_halratio"] = nohal
    return stores


def test_all_readers_agree(tooling, tmp_path):
    pipe, gradlew = tooling
    stores = _stores(tmp_path)
    schema2 = tmp_path / "schema2"
    shutil.copytree(FIXTURE, schema2)
    p = schema2 / "calibration.json"
    doc = json.loads(p.read_text(encoding="utf-8"))
    doc["schemaVersion"] = 2
    p.write_text(json.dumps(doc, indent=2), encoding="utf-8")

    # Python
    for name, d in stores.items():
        assert calib_store.validate(d) == [], name
    probs = calib_store.validate(schema2)
    assert probs and "schemaVersion 2 is not supported" in probs[0]

    # C++ and Kotlin accept every store (the env var is read by one test in each reader), and refuse schema 2.
    for name, d in stores.items():
        env = dict(os.environ, EDGECAM_STORE=str(d))
        env.pop("EDGECAM_SCHEMA2_STORE", None)
        out = _run(["ctest", "--preset", "host", "-R", "LoadsProvisionalStoreWhenPresent", "-V"], pipe, env)
        assert "Passed" in out and "Skipped" not in out and "SKIPPED" not in out, f"C++ {name}:\n{out[-2000:]}"
        _run([str(gradlew), ":core:test", "--tests", "com.edgecam.core.calibration.CalibrationStoreTest.externalProvisionalStoreLoads"],
             ROOT, env)
    env = dict(os.environ, EDGECAM_SCHEMA2_STORE=str(schema2))
    env.pop("EDGECAM_STORE", None)
    out = _run(["ctest", "--preset", "host", "-R", "RefusesSchema2StoreWhenPresent", "-V"], pipe, env)
    assert "Passed" in out and "SKIPPED" not in out, out[-2000:]
    _run([str(gradlew), ":core:test", "--tests", "com.edgecam.core.calibration.CalibrationStoreTest.externalSchema2StoreIsUnsupported"],
         ROOT, env)

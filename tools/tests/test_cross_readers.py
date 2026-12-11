"""Cross-reader agreement: Python, Kotlin and C++ calibration store readers on the same folders."""
import json
import os
import pathlib
import shutil
import xml.etree.ElementTree as ET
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


def _kotlin_leg(gradlew, test, env):
    """Run one CalibrationStoreTest method, forcing a rerun, and prove it ran (not skipped by Assume)."""
    results = ROOT / "core" / "build" / "test-results" / "test"
    for old in results.glob("TEST-*CalibrationStoreTest.xml"):
        old.unlink()
    _run([str(gradlew), ":core:test", "--rerun", "--tests",
          f"com.edgecam.core.calibration.CalibrationStoreTest.{test}"], ROOT, env)
    xmls = list(results.glob("TEST-*CalibrationStoreTest.xml"))
    assert xmls, f"no CalibrationStoreTest result XML for {test}"
    cases = [c for c in ET.parse(xmls[0]).getroot().iter("testcase") if c.get("name") == test]
    assert len(cases) == 1, f"{test} did not run"
    c = cases[0]
    assert c.find("skipped") is None, f"{test} was skipped"
    assert c.find("failure") is None and c.find("error") is None, f"{test} failed"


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
        _kotlin_leg(gradlew, "externalProvisionalStoreLoads", env)
    env = dict(os.environ, EDGECAM_SCHEMA2_STORE=str(schema2))
    env.pop("EDGECAM_STORE", None)
    out = _run(["ctest", "--preset", "host", "-R", "RefusesSchema2StoreWhenPresent", "-V"], pipe, env)
    assert "Passed" in out and "SKIPPED" not in out, out[-2000:]
    _kotlin_leg(gradlew, "externalSchema2StoreIsUnsupported", env)


def _bad_file_stores(tmp_path):
    """Python-written copies of the fixture whose file key is not a bare name; each named file really exists."""
    out = {}
    for label, key, real, name in [
        ("parent", "hotPixels", "hotpixels.bin", "../hotpixels.bin"),
        ("absolute", "shading", "shading_gain.bin", None),
        ("subfolder", "hotPixels", "hotpixels.bin", "sub/hotpixels.bin"),
        ("dotdot", "shading", "shading_gain.bin", ".."),
    ]:
        parent = tmp_path / f"bad_{label}"
        d = parent / "0"
        shutil.copytree(FIXTURE, d)
        shutil.copy(d / real, parent / real)
        (d / "sub").mkdir()
        shutil.copy(d / real, d / "sub" / real)
        doc, hot, gains = calib_store.read_store(d)
        calib_store.write_store(d, doc, hot, gains)  # Python writes the store, then the key is pointed elsewhere
        p = d / "calibration.json"
        doc = json.loads(p.read_text(encoding="utf-8"))
        doc[key]["file"] = str((parent / real).resolve()) if name is None else name
        p.write_text(json.dumps(doc, indent=2), encoding="utf-8")
        out[label] = d
    return out


def test_all_readers_reject_non_bare_file_names(tooling, tmp_path):
    """M1: Python, C++ and Kotlin all refuse the same Python-written stores whose file key leaves the camera folder."""
    pipe, gradlew = tooling
    for label, d in _bad_file_stores(tmp_path).items():
        probs = calib_store.validate(d)
        assert any(".file" in p and "bare file name" in p for p in probs), (label, probs)
        env = dict(os.environ, EDGECAM_BAD_FILE_STORE=str(d))
        out = _run(["ctest", "--preset", "host", "-R", "RejectsBadFileStoreWhenPresent", "-V"], pipe, env)
        assert "Passed" in out and "SKIPPED" not in out and "Skipped" not in out, f"C++ {label}:\n{out[-2000:]}"
        _kotlin_leg(gradlew, "externalBadFileStoreIsInvalid", env)

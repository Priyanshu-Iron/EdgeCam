import copy
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
sys.path.insert(0, str(ROOT / "tools"))

from edgecam_tools import report  # noqa: E402

PROFILE = {
    "model": "moto edge 70", "buildFingerprint": "fp", "apiLevel": 36, "appVersion": "0.1", "generatedAt": "now",
    "cameras": {
        "0": {
            "advertised": {
                "android.sensor.info.exposureTimeRange": [31000, 249986056],
                "android.sensor.info.sensitivityRange": [50, 6400],
                "android.sensor.info.pixelArraySize": [4096, 3072],
            },
            "tests": {
                "longExposure": {"verdict": "does_not_work", "source": "phone", "reason": "capped",
                                 "evidence": {"maxWorkingExposureNs": 249986056}},
                "burstRate": {"verdict": "works", "source": "phone", "evidence": {"raw16": {"fps": 29.5}}},
                "ois": {"verdict": "inconclusive", "source": "phone", "reason": "awaiting PC analysis", "evidence": {}},
            },
        }
    },
}


def test_table_long_exposure_row():
    rows = [r for r in report.camera_table(PROFILE, "0").splitlines() if "Long exposure" in r]
    assert len(rows) == 1
    cells = [c.strip() for c in rows[0].strip("|").split("|")]
    assert "0.25 s" in cells[1] and "0.25 s" in cells[2] and "does_not_work" in cells[3]


def test_cannot_do_one_line():
    lines = report.cannot_do(PROFILE, "0")
    assert len(lines) == 1 and report.FALLBACKS["longExposure"] in lines[0]


def test_not_determined_one_line():
    lines = report.not_determined(PROFILE, "0")
    assert len(lines) == 1 and "awaiting PC analysis" in lines[0]


def test_render_incomplete_line_and_removal():
    text = report.render(PROFILE, {"0": "main"}, None, None)
    assert "M0 is incomplete: 1 tests have no verdict." in text
    assert text.splitlines()[0].startswith("# ")
    assert text.index("## Device") < text.index("## Camera 0 (main)") < text.index("## Stock camera baseline") \
        < text.index("## Cross-check") < text.index("## What this phone cannot do") < text.index("## Not determined")
    done = copy.deepcopy(PROFILE)
    done["cameras"]["0"]["tests"]["ois"]["verdict"] = "works"
    assert "M0 is incomplete" not in report.render(done, {"0": "main"}, None, None)


def test_inconclusive_not_in_cannot_do():
    text = report.render(PROFILE, {"0": "main"}, None, None)
    cannot = text.split("## What this phone cannot do")[1].split("## Not determined")[0]
    assert "awaiting PC analysis" not in cannot and "(`ois`)" not in cannot


def test_full_res_detail_note_when_full_res_not_works():
    p = copy.deepcopy(PROFILE)
    p["cameras"]["0"]["tests"]["fullResRaw"] = {"verdict": "does_not_work", "reason": "x", "evidence": {}}
    assert "Full-resolution RAW is not available to this app; the detail check was not run." in report.render(p, {}, None, None)


def test_fallbacks_cover_every_probe_test_name():
    src = (ROOT / "core/src/main/kotlin/com/edgecam/core/DeviceProfile.kt").read_text()
    names = re.findall(r'const val \w+ = "(\w+)"', src.split("object ProbeTestNames")[1].split("}")[0])
    assert len(names) == 10
    for n in names:
        assert n in report.FALLBACKS, n


def test_stock_section_lists_photos_with_fractions():
    stock = {"iso_min": 400, "iso_max": 12800, "exposure_min_s": 0.01, "exposure_max_s": 0.05,
             "within_review_range": True,
             "photos": [{"file": "a.jpg", "iso": 12800, "exposure_s": 0.05},
                        {"file": "b.jpg", "iso": 400, "exposure_s": 0.01},
                        {"file": "c.jpg", "error": "bad"}]}
    text = report.render(PROFILE, {"0": "main"}, stock, None)
    section = text.split("## Stock camera baseline")[1].split("## Cross-check")[0]
    assert "| a.jpg | 12800 | 1/20 s |" in section
    assert "| b.jpg | 400 | 1/100 s |" in section
    assert "c.jpg" in section


def test_roles_main_ultrawide_front():
    import m0_report

    def cam(facing, size, focal):
        return {"advertised": {"android.lens.facing": facing, "android.sensor.info.physicalSize": size,
                               "android.lens.info.availableFocalLengths": focal}, "tests": {}}

    profile = {"cameras": {"0": cam(1, [9.0, 7.0], [5.4]), "2": cam(1, [4.0, 3.0], [2.0]),
                           "3": cam(0, [4.0, 3.0], [2.5])}}
    assert m0_report.roles_from(profile) == {"0": "main", "2": "ultrawide", "3": "front"}


def _write_profile_and_overrides(tmp_path, overrides_fp):
    import json
    profile_path = tmp_path / "device_profile.json"
    profile_path.write_text(json.dumps(PROFILE))
    overrides = {
        "buildFingerprint": overrides_fp,
        "cameras": {
            "0": {"ois": {"source": "pc", "verdict": "works", "evidence": {"slope": 0.1}}},
            "9": {"ois": {"source": "pc", "verdict": "works", "evidence": {}}},
        },
    }
    (tmp_path / "profile_overrides.json").write_text(json.dumps(overrides))
    return profile_path


def test_merge_overrides_matching_fingerprint_replaces_tests_as_pc():
    from edgecam_tools.overrides import merge_overrides
    overrides = {"buildFingerprint": "fp", "cameras": {
        "0": {"ois": {"source": "phone", "verdict": "works", "evidence": {"slope": 0.1}}},
        "9": {"ois": {"verdict": "works", "evidence": {}}},
    }}
    merged = merge_overrides(PROFILE, overrides)
    tests = merged["cameras"]["0"]["tests"]
    assert tests["ois"] == {"source": "pc", "verdict": "works", "evidence": {"slope": 0.1}}
    assert tests["burstRate"] == PROFILE["cameras"]["0"]["tests"]["burstRate"]
    assert set(merged["cameras"]) == {"0"}  # cameras absent from the profile are ignored, as in DeviceProfileJson.merge
    assert PROFILE["cameras"]["0"]["tests"]["ois"]["verdict"] == "inconclusive"  # input not mutated


def test_merge_overrides_stale_fingerprint_is_ignored():
    from edgecam_tools.overrides import merge_overrides
    overrides = {"buildFingerprint": "old", "cameras": {"0": {"ois": {"verdict": "works", "evidence": {}}}}}
    assert merge_overrides(PROFILE, overrides) == PROFILE


def test_m0_report_overrides_flag_merges_matching_file(tmp_path):
    import m0_report
    profile_path = _write_profile_and_overrides(tmp_path, "fp")
    out = tmp_path / "r.md"
    m0_report.main([str(profile_path), "--overrides", str(tmp_path / "profile_overrides.json"), "--out", str(out)])
    text = out.read_text()
    assert "awaiting PC analysis" not in text


def test_m0_report_uses_overrides_beside_profile_by_default(tmp_path):
    import m0_report
    profile_path = _write_profile_and_overrides(tmp_path, "fp")
    out = tmp_path / "r.md"
    m0_report.main([str(profile_path), "--out", str(out)])
    assert "awaiting PC analysis" not in out.read_text()


def test_m0_report_ignores_overrides_with_stale_fingerprint(tmp_path, capsys):
    import m0_report
    profile_path = _write_profile_and_overrides(tmp_path, "old-build")
    out = tmp_path / "r.md"
    m0_report.main([str(profile_path), "--overrides", str(tmp_path / "profile_overrides.json"), "--out", str(out)])
    assert "awaiting PC analysis" in out.read_text()
    assert "fingerprint" in capsys.readouterr().out


def test_unprobed_camera_is_one_line_not_an_empty_table():
    p = copy.deepcopy(PROFILE)
    p["cameras"]["2"] = {"advertised": {}, "tests": {}}
    text = report.render(p, {"0": "main", "2": "ultrawide"}, None, None)
    section = text.split("## Camera 2 (ultrawide)")[1].split("## Stock camera baseline")[0]
    assert "not probed" in section.lower()
    assert "| Capability" not in section and "|---|" not in section


def test_no_full_res_note_for_cameras_without_a_full_res_result():
    p = copy.deepcopy(PROFILE)
    p["cameras"]["1"] = {"advertised": {}, "tests": {
        "fullResRaw": {"verdict": "does_not_work", "reason": "x", "evidence": {}}}}
    p["cameras"]["2"] = {"advertised": {}, "tests": {}}
    text = report.render(p, {}, None, None)
    note = "Full-resolution RAW is not available to this app; the detail check was not run."
    assert text.count(note) == 1
    assert note in text.split("## Camera 1")[1].split("## Camera 2")[0]
    assert note not in text.split("## Camera 0")[1].split("## Camera 1")[0]
    assert note not in text.split("## Camera 2")[1].split("## Stock camera baseline")[0]
    p["cameras"]["1"]["tests"]["fullResRaw"]["verdict"] = "works"
    assert note not in report.render(p, {}, None, None)

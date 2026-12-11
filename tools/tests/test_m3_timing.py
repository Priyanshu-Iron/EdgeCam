import json
import pathlib
import sys
import pytest
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import m3_timing as t  # noqa: E402


def rec(**kw):
    base = dict(schemaVersion=1, jobId="j", state="done", hotPath="memory", timings={})
    base.update(kw)
    return base


def test_durations():
    job = rec(timings=dict(shutterNs=0, savedNs=3_200_000_000, shutterReadyNs=600_000_000, startedNs=400_000_000,
                           queuedNs=350_000_000, preparedNs=500_000_000, pipelineDoneNs=2_600_000_000,
                           encodedNs=3_100_000_000, framesReadyNs=300_000_000))
    d = t.durations_ms(job)
    assert d["shutter_to_saved"] == pytest.approx(3200)
    assert d["shutter_to_shutter"] == pytest.approx(600)
    assert d["capture"] == pytest.approx(300)
    assert d["queue_wait"] == pytest.approx(50)
    assert d["prepare"] == pytest.approx(100)
    assert d["pipeline"] == pytest.approx(2100)
    assert d["encode"] == pytest.approx(500)
    assert d["save"] == pytest.approx(100)
    assert d["burst_write"] is None


def test_verdict():
    assert t.hot_path_verdict([3000] * 10, [3400] * 10)[0] == "folder"
    assert t.hot_path_verdict([3000] * 10, [4200] * 10)[0] == "memory"
    assert t.hot_path_verdict([3000] * 10, [3600] * 10)[0] == "memory"
    v, reason = t.hot_path_verdict([3000] * 10, [3400] * 4)
    assert v == "inconclusive" and "folder" in reason
    v, reason = t.hot_path_verdict([3000] * 10, [3400] * 10)
    assert "3000" in reason and "3400" in reason and "4000" in reason and "500" in reason
    assert t.hot_path_verdict([3000] * 10, [4000] * 10)[0] == "memory"  # 1000 over memory
    assert t.hot_path_verdict([3600] * 5, [4000] * 5)[0] == "folder"    # boundaries inclusive


def test_budgets():
    s = t.summarise([rec(timings=dict(shutterNs=0, savedNs=4_300_000_000))], "memory")
    out = dict(t.budget_verdicts({"memory": s}))
    assert out["HDR result median under 4000 ms (memory)"] == "missed by 300 ms"
    assert out["Ring fps median at least 29.5 (memory)"] == "not measured"
    assert out["Shutter-to-shutter median under 1000 ms (memory)"] == "not measured"
    assert out["Peak RSS under 1.5e9 bytes (memory)"] == "not measured"


def test_summarise_counts():
    ok = dict(timings=dict(shutterNs=0, savedNs=3_000_000_000), ultraHdr=True, calibration="store", ringFps=30.0,
              peakRssBytes=100)
    j1 = rec(**ok)
    j2 = rec(**{**ok, "ultraHdr": False, "calibration": "none", "peakRssBytes": 200})
    j3 = rec(state="failed", timings=dict(shutterNs=0, savedNs=99_000_000_000), error="boom")
    s = t.summarise([j1, j2, j3], "memory")
    assert (s["ultra_hdr_count"], s["uncalibrated_count"], s["failed_count"]) == (1, 1, 1)
    assert s["count"] == 2
    assert s["median"]["shutter_to_saved"] == pytest.approx(3000)
    assert s["peak_rss_max"] == 200 and s["ring_fps_median"] == 30.0


def test_load_jobs_skips_other_schema(tmp_path):
    (tmp_path / "a.json").write_text(json.dumps(rec(jobId="a")))
    (tmp_path / "b.json").write_text(json.dumps(rec(jobId="b", schemaVersion=2)))
    (tmp_path / "c.json").write_text("{nope")
    jobs, skipped = t.load_jobs_with_skipped(tmp_path)
    assert [j["jobId"] for j in jobs] == ["a"] and len(skipped) == 2
    assert [j["jobId"] for j in t.load_jobs(tmp_path)] == ["a"]

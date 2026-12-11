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


def shot(i, saved_ms, s2s_ms=500, **kw):
    ns = 10_000_000_000 * i
    return rec(jobId=f"j{i}", ringFps=30.0, peakRssBytes=1e8,
               timings=dict(shutterNs=ns, savedNs=ns + int(saved_ms * 1e6), shutterReadyNs=ns + int(s2s_ms * 1e6)), **kw)


def summary_of(jobs, path="memory"):
    return t.summarise(jobs, path, t.queue_context(jobs))


def test_budgets_default_path_only_with_p90():
    jobs = [shot(i, 3000) for i in range(8)] + [shot(8, 4300), shot(9, 4300)]  # median 3000, p90 4300
    s = summary_of(jobs)
    out = dict(t.budget_verdicts({"memory": s, "folder": summary_of(jobs, "folder")}, "memory"))
    assert out["HDR result p90 under 4000 ms"] == "missed by 300 ms"
    assert out["Shutter-to-shutter median under 1000 ms (empty queue)"] == "met"
    assert out["Shutter-to-shutter median under 1000 ms (back-to-back)"] == "not measured (n<5)" or \
        out["Shutter-to-shutter median under 1000 ms (back-to-back)"] == "not measured"
    assert out["Viewfinder ringFps median at least 29.5"] == "met"
    assert out["Peak RSS maximum under 1.5e9 bytes"] == "met"
    assert len(out) == 5 and not any("folder" in k for k in out)  # other paths get no budget lines


def test_budget_needs_five_shots_and_measured_values():
    s = summary_of([shot(i, 4300) for i in range(4)])
    out = dict(t.budget_verdicts({"memory": s}, "memory"))
    assert out["HDR result p90 under 4000 ms"] == "not measured (n<5)"
    s = summary_of([rec(timings=dict(shutterNs=0, savedNs=1))])
    assert dict(t.budget_verdicts({"memory": s}, "memory"))["Viewfinder ringFps median at least 29.5"] == "not measured"
    assert all(r == "not measured" for _, r in t.budget_verdicts({}, "memory"))


def test_shutter_to_shutter_split():
    # shot 1 starts 10 s after shot 0 (empty queue); shot 2 starts 1 s after shot 1, before it was saved (back-to-back)
    j0 = rec(jobId="a", timings=dict(shutterNs=0, savedNs=3_000_000_000, shutterReadyNs=500_000_000))
    j1 = rec(jobId="b", timings=dict(shutterNs=10_000_000_000, savedNs=13_000_000_000, shutterReadyNs=10_700_000_000))
    j2 = rec(jobId="c", timings=dict(shutterNs=11_000_000_000, savedNs=16_000_000_000, shutterReadyNs=11_900_000_000))
    s = summary_of([j0, j1, j2])
    assert s["median"]["shutter_to_shutter_empty"] == pytest.approx(700)
    assert s["median"]["shutter_to_shutter_back_to_back"] == pytest.approx(900)


def test_summarise_counts():
    ok = dict(timings=dict(shutterNs=0, savedNs=3_000_000_000), ultraHdr=True, calibration="store", ringFps=30.0,
              peakRssBytes=100)
    j1 = rec(**ok)
    j2 = rec(**{**ok, "ultraHdr": False, "calibration": "none", "peakRssBytes": 200})
    j3 = rec(state="failed", timings=dict(shutterNs=0, savedNs=99_000_000_000), error="boom", peakRssBytes=900)
    j4 = rec(jobId="q", state="running", attempts=2, timings=dict(shutterNs=0))
    s = t.summarise([j1, j2, j3, j4], "memory")
    assert (s["ultra_hdr_count"], s["uncalibrated_count"], s["failed_count"]) == (1, 1, 1)
    assert s["count"] == 2 and s["nonTerminal"] == 1 and s["nonTerminalJobs"] == [("q", "running")]
    assert s["retriedJobs"] == ["q"]
    assert s["median"]["shutter_to_saved"] == pytest.approx(3000)
    assert s["peak_rss_max"] == 900 and s["ring_fps_median"] == 30.0  # RSS includes the failed job


def test_non_numeric_timings_are_missing():
    j = rec(timings=dict(shutterNs="x", savedNs=5, queuedNs=True, startedNs=float("nan"), preparedNs=None))
    d = t.durations_ms(j)
    assert all(v is None for v in d.values())
    assert t.durations_ms(rec(timings="bad"))["capture"] is None


def test_verdict_reasons():
    v, r = t.hot_path_verdict([3000] * 3, [3400] * 4)
    assert v == "inconclusive" and "memory (3)" in r and "folder (4)" in r and "default unchanged" in r
    assert "Keep input burst" in t.hot_path_verdict([3000] * 5, [5000] * 5)[1]


def test_load_jobs_skips_other_schema(tmp_path):
    (tmp_path / "a.json").write_text(json.dumps(rec(jobId="a")))
    (tmp_path / "b.json").write_text(json.dumps(rec(jobId="b", schemaVersion=2)))
    (tmp_path / "c.json").write_text("{nope")
    jobs, skipped = t.load_jobs_with_skipped(tmp_path)
    assert [j["jobId"] for j in jobs] == ["a"] and len(skipped) == 2
    assert [j["jobId"] for j in t.load_jobs(tmp_path)] == ["a"]


def test_refused_calibration_counts_as_uncalibrated():
    ok = dict(timings=dict(shutterNs=0, savedNs=3_000_000_000))
    jobs = [rec(jobId="a", calibration="store", **ok),
            rec(jobId="b", calibration="none", **ok),
            rec(jobId="c", calibration="refused: calibration does not match this camera; processed uncalibrated", **ok),
            rec(jobId="d", **ok)]
    assert t.summarise(jobs, "memory")["uncalibrated_count"] == 2
    assert not t.is_uncalibrated(None) and not t.is_uncalibrated("store")

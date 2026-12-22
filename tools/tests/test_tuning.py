"""The tuning rule on scripted metrics, and the measurement on a synthetic chart scene through the real pipeline."""
import json
import os
import subprocess
import sys
from pathlib import Path

import numpy as np
import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))

import tune
from edgecam_tools import synth_burst, synth_session, tuned_params, tuning
from edgecam_tools.tuning import BurstMetrics, Candidate

CLI = Path(os.environ.get("EDGECAM_PIPELINE_CLI", ROOT / "pipeline/build/host/cli/pipeline-cli"))
HDR = {"merge.temporalStrength": 8.0, "merge.spatialStrength": 1.0, "finish.sharpenAmount": 0.3, "finish.sharpenSigma": 1.0}
NIGHT = {**HDR, "finish.sharpenAmount": 0.2, "finish.shadingStrength": 1.0}
T, S, A, G, V = "merge.temporalStrength", "merge.spatialStrength", "finish.sharpenAmount", "finish.sharpenSigma", "finish.shadingStrength"


def bm(snr=20.0, mtf=1.0, acutance=0.80, overshoot=0.06, de=3.0, corner=10.0, luma=1.0):
    return BurstMetrics(snr, mtf, acutance, overshoot, de, corner, luma)


def cand(overlay, **kw):
    return Candidate(overlay, {"a": bm(**kw), "b": bm(**kw)})


def _bursts(mode, setup, times):
    return [{"name": f"{mode}{t}", "mode": mode, "setup": setup, "timeMs": t, "params": {}} for t in times]


def test_split():
    tune_set, held, warnings = tuning.split(_bursts("hdr", "T10", [1, 3, 5, 7]) + _bursts("night", "T10", [8, 6, 4, 2]))
    assert tune_set == ["hdr1", "hdr5", "night2", "night6"] and held == ["hdr3", "hdr7", "night4", "night8"] and warnings == []
    tune_set, held, warnings = tuning.split(_bursts("hdr", "T3", [1, 2, 3]))
    assert (tune_set, held, warnings) == (["hdr1", "hdr3"], ["hdr2"], ["hdr at T3: 3 bursts, not 4"])


def test_refuse_benchmark(tmp_path):
    (tmp_path / "session.json").write_text(json.dumps({"session": "B1", "startMs": 100, "marks": [], "images": [{"datetaken": 200}]}))
    tuning.refuse_benchmark(_bursts("hdr", "T3", [99, 201]), [tmp_path])
    with pytest.raises(ValueError, match="benchmark"):
        tuning.refuse_benchmark(_bursts("hdr", "T3", [150]), [tmp_path])


def test_stage1_choice():
    base = cand({})
    c = [base, cand({T: 16.0}, snr=21.0, mtf=0.97, acutance=0.79), cand({T: 16.0, S: 2.0}, snr=21.5, mtf=0.93), cand({T: 4.0, S: 0.5}, snr=18.0)]
    assert tuning.choose(1, c, base, HDR).overlay == {T: 16.0}


def test_stage1_tie_prefers_fewer_changes():
    base = cand({})
    c = [cand({T: 16.0, S: 0.5}, snr=21.1), cand({T: 16.0}, snr=21.0), base]
    assert tuning.choose(1, c, base, HDR).overlay == {T: 16.0}


def test_tie_prefers_values_near_the_defaults():
    base = cand({}, acutance=0.7)
    c = [base, cand({A: 0.1}, acutance=0.8), cand({A: 0.45}, acutance=0.8)]
    assert tuning.choose(2, c, base, HDR).overlay == {A: 0.45}


def test_stage2_choice():
    base = cand({}, snr=21.0)
    c = [base, cand({A: 0.45, G: 1.4}, acutance=0.86, snr=20.3), cand({A: 0.45}, acutance=0.84, snr=20.7, overshoot=0.09, de=3.2),
         cand({G: 0.8}, acutance=0.834, snr=21.0)]
    assert tuning.choose(2, c, base, HDR).overlay == {A: 0.45}


@pytest.mark.parametrize("incumbent, candidate, ok", [(0.06, 0.13, False), (0.06, 0.10, True), (0.12, 0.13, False), (0.12, 0.12, True)])
def test_stage2_overshoot_cap(incumbent, candidate, ok):
    assert tuning.feasible(2, cand({A: 0.45}, overshoot=candidate), cand({}, overshoot=incumbent)) is ok


def test_stage3_choice():
    base = cand({})
    c = [cand({V: 0.6}, corner=13.0, luma=0.66), cand({V: 0.8}, corner=12.0, luma=0.82), base]
    assert tuning.choose(3, c, base, NIGHT, base).overlay == {V: 0.8}


def test_a_candidate_without_metrics_is_never_chosen():
    base = cand({})
    assert tuning.choose(1, [Candidate({T: 16.0}, {}, "a: chart not found"), base], base, HDR) is base


def test_stage_grids():
    assert [len(tuning.stage_overlays(s, {}, NIGHT)) for s in (1, 2, 3)] == [9, 12, 3]
    assert {T: 16.0} in tuning.stage_overlays(2, {T: 16.0}, NIGHT) and {} in tuning.stage_overlays(1, {}, HDR)


def _scripted(name, overlay):
    """Strong merge, more sharpening and less shading all help; held-out bursts (h...) lose colour once the shading changes."""
    held, shading = name.startswith("h"), overlay.get(V, 1.0)
    return bm(snr=20 + 2 * (overlay.get(T, 8.0) == 16.0), acutance=0.8 + 0.1 * (overlay.get(A, 0.2) == 0.3),
              corner=10 + 10 * (1 - shading), luma=shading, de=3 + 2 * (held and shading != 1.0))


def test_run_mode_reverts_the_stage_that_fails():
    r = tuning.run_mode("night", NIGHT, ["t1", "t2"], ["h1", "h2"], _scripted)
    assert [s["choice"] for s in r["stages"]] == [{T: 16.0}, {T: 16.0, A: 0.3}, {T: 16.0, A: 0.3, V: 0.8}]
    assert r["choice"] == {T: 16.0, A: 0.3} and r["heldOut"] == "accepted after reverting stage 3"
    assert [len(s["candidates"]) for s in r["stages"]] == [9, 12, 3]


def test_run_mode_rejects_and_keeps_defaults():
    r = tuning.run_mode("hdr", HDR, ["t1"], ["h1"], lambda n, o: bm(snr=20 + (1 if n == "t1" else -1) * (T in o)))
    assert r["choice"] == {} and r["heldOut"] == "rejected"
    r = tuning.run_mode("hdr", HDR, ["t1"], ["h1"], lambda n, o: bm())
    assert r["choice"] == {} and r["heldOut"].startswith("defaults kept")


def test_run_mode_leaves_out_bursts_it_cannot_measure():
    def measure(name, overlay):
        if name in ("t2", "h1"):
            raise tuning.MeasureError("chart not found")
        return bm()
    r = tuning.run_mode("hdr", HDR, ["t1", "t2"], ["h1", "h2"], measure)
    assert r["excluded"] == {"t2": "chart not found", "h1": "chart not found"} and r["tuningBursts"] == ["t1"]
    assert tuning.run_mode("hdr", HDR, ["t1"], ["h1"], measure)["heldOut"] == "not tuned: no usable held-out bursts"


def test_corners_ignore_the_light_falloff_and_the_chart():
    rng = np.random.default_rng(3)
    y = np.broadcast_to(np.linspace(0.5, 0.3, 400), (300, 400)) + rng.normal(0, 0.004, (300, 400))
    snr, luma = tuning.corners(y, [])
    assert snr == pytest.approx(np.mean([20 * np.log10(v / 0.004) for v in (0.49, 0.31)]), abs=0.3) and luma == pytest.approx(0.4, abs=0.002)
    assert tuning.corners(y, [(0, 0, 199, 299)])[1] == pytest.approx(0.31, abs=0.002)
    assert tuning.corners(y, [(0, 0, 399, 299)]) == (None, None)


def _session(root, params=None, version=0):
    """Session T with one setup and 4 HDR and 4 Night jobs; the bursts are only their burst.json."""
    (root / "T").mkdir()
    (root / "T/session.json").write_text(json.dumps({"session": "T", "startMs": 50, "marks": [
        {"setup": "T10", "atMs": 60, "lux": 10, "phase": "before"}]}))
    (root / "jobs").mkdir()
    for i in range(8):
        name = f"2026-01-01_00-00-0{i}"
        (root / "bursts" / name).mkdir(parents=True)
        (root / "bursts" / name / "burst.json").write_text(f'{{"n": {i}}}')
        (root / "jobs" / f"{i}.json").write_text(json.dumps({
            "jobId": str(i), "mode": "hdr" if i < 4 else "night", "createdAtMs": 100 + i, "input": {"kind": "folder", "folder": f"/phone/bursts/{name}"},
            "tunedParamsVersion": version, "paramsJson": json.dumps(params or ({} if i < 4 else {"finish": {"sharpenAmount": 0.2}}))}))
    tuned_params.write(root / "tuned.json", tuned_params.empty())
    (root / "cli").write_text("")
    return ["--cli", str(root / "cli"), "--calibration", str(root), "--jobs", str(root / "jobs"), "--bursts", str(root / "bursts"), "--session-t", str(root / "T"),
            "--benchmark-sessions", "--tuned", str(root / "tuned.json"), "--json", str(root / "tuning.json"), "--work", str(root / "work")]


def test_dry_run_writes_nothing(tmp_path, capsys):
    args = _session(tmp_path)
    before = sorted(tmp_path.rglob("*"))
    assert tune.main([*args, "--dry-run"]) == 0
    out = capsys.readouterr().out
    assert "hdr: 21 candidates" in out and "night: 24 candidates" in out and "Held out: 2026-01-01_00-00-01 (hdr T10)" in out
    assert sorted(tmp_path.rglob("*")) == before and tuned_params.load(tmp_path / "tuned.json")["version"] == 0


def test_writes_the_next_version(tmp_path, monkeypatch):
    seen = []

    def measure(self, name, params):
        seen.append(params)
        self.pipeline_version = "test"
        return bm(snr=20 + (params.get("merge", {}).get("temporalStrength") == 16.0))
    monkeypatch.setattr(tuning.Measurer, "measure", measure)
    assert tune.main(_session(tmp_path)) == 0
    doc = tuned_params.load(tmp_path / "tuned.json")
    assert doc["version"] == 1 and doc["modes"] == {m: {"merge": {"temporalStrength": 16.0}} for m in ("hdr", "night")}
    assert doc["heldOut"] == {"hdr": "accepted", "night": "accepted"} and len(doc["tuningBursts"]) == len(doc["heldOutBursts"]) == 4
    assert doc["pipelineVersion"] == "test" and len(doc["inputsSha256"]) == 64
    assert {"finish": {"sharpenAmount": 0.2}} in seen  # the job's own parameters are the base
    report = json.loads((tmp_path / "tuning.json").read_text())
    assert len(report["modes"]["night"]["stages"][1]["candidates"]) == 12


def test_refuses_bursts_taken_with_tuned_params(tmp_path, capsys):
    assert tune.main(_session(tmp_path, version=1)) == 1
    assert "taken with tuned params version 1, not 0" in capsys.readouterr().err


def test_refuses_mixed_settings():
    bursts = _bursts("night", "T3", [1, 2])
    bursts[0]["params"] = {"finish": {"sharpenAmount": 0.5}}
    with pytest.raises(ValueError, match="same settings"):
        tuning.mode_defaults(bursts, "night")


@pytest.mark.skipif(not CLI.exists(), reason="pipeline-cli not built")
def test_measures_a_burst_through_the_pipeline(tmp_path):
    """The whole path on a noisy synthetic chart wall: merging harder must measure as less noise, sharpening as more acutance."""
    scene = synth_session._wall(0.25, 3, 60)
    h, w = (n // 16 * 16 for n in scene.shape[:2])
    linear = scene[:h, :w]
    mosaic = linear[..., 1].copy()          # GBRG
    mosaic[0::2, 1::2], mosaic[1::2, 0::2] = linear[0::2, 1::2, 2], linear[1::2, 0::2, 0]
    a, b, rng = 2.0, 30.0, np.random.default_rng(5)
    signal = mosaic * 500
    frames = [np.clip(np.rint(64 + signal + rng.normal(size=signal.shape) * np.sqrt(a * signal + b)), 0, 1023).astype(np.uint16) for _ in range(6)]
    synth_burst.write_frames(tmp_path / "bursts/one", frames, a=a, b=b, iso=synth_burst.ISO, exposure_ns=synth_burst.EXPOSURE_NS)
    synth_burst.write_matching_calibration(tmp_path / "cal/0", w, h, a, b)
    m = tuning.Measurer(CLI, tmp_path / "cal/0", tmp_path / "bursts", tmp_path / "work")
    weak, base, sharp = (m.measure("one", p) for p in ({"merge": {"temporalStrength": 4.0}}, {}, {"finish": {"sharpenAmount": 0.45}}))
    print(weak, base, sharp, sep="\n")
    assert base.snr_s_db > weak.snr_s_db and base.corner_snr > weak.corner_snr
    assert sharp.acutance > base.acutance and sharp.overshoot >= base.overshoot
    assert base.corner_luma > 0 and 0 < base.mean_de < 20 and m.pipeline_version

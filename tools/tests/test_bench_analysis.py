"""The analysis on synthetic sessions of three made-up apps. Nothing here is a measurement of a real camera."""
import json
import pathlib
import subprocess
import sys
import types

import numpy as np
import pytest
from PIL import Image

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import bench_analyse
from edgecam_tools import bench_analysis as ba, colour, shot_list, synth_session, synth_sky
from edgecam_tools.synth_calibration import write_burst_folder, write_dng
from test_bench_register import wedge_scene

APPS = ("edgecam", "stock", "gcam")
SETUPS = {s.id: s for s in shot_list.load()[1]}
MISSING_TUNED = pathlib.Path("no-such-tuned-file.json")
DIFFERENCES = {"C5-night": {"edgecam": {"noise": 0.004}, "stock": {"noise": 0.008}, "gcam": {"noise": 0.004}},
               "C100-1x": {"edgecam": {"blurMm": 0.25}, "stock": {"blurMm": 0.25}, "gcam": {"blurMm": 0.40}}}


def _outcome(bench, metric, condition, a, b):
    found = [c for c in bench["comparisons"] if (c["metric"], c["condition"], c["a"], c["b"]) == (metric, condition, a, b)]
    assert len(found) == 1
    return found[0]["outcome"]


@pytest.fixture(scope="module")
def sessions(tmp_path_factory):
    return synth_session.write_synthetic_session(tmp_path_factory.mktemp("synthetic"), DIFFERENCES)


@pytest.fixture(scope="module")
def bench(sessions, tmp_path_factory):
    return ba.analyse_sessions(sessions, tmp_path_factory.mktemp("out"), {}, None, MISSING_TUNED)


def test_synthetic_session_winners(bench):
    assert bench["notAnalysed"] == []
    assert _outcome(bench, "snrS", "C5-night", "edgecam", "stock") == "win"
    assert _outcome(bench, "snrS", "C5-night", "edgecam", "gcam") == "tie"
    assert _outcome(bench, "mtf50Mm", "C100-1x", "edgecam", "gcam") == "win"
    assert _outcome(bench, "mtf50Mm", "C100-1x", "edgecam", "stock") == "tie"
    assert bench["residualFlags"] == [] and bench["cells"]["acutance"]["C100-1x"]["stock"]["n"] == 3
    assert "C5-night" not in bench["cells"]["acutance"]
    assert bench["modes"]["astro"]["gcam"]["verdict"] == "not decided" and bench["success"]["verdict"] != "met"
    assert any(m["metric"] == "dr1" and "no photos of DR" in m["reason"] for m in bench["notMeasured"])
    json.dumps(bench, allow_nan=False)


def test_not_analysed(sessions, tmp_path):
    folder = tmp_path / "B1"
    folder.mkdir()
    doc = json.loads((sessions[0] / "session.json").read_text())
    doc["images"] = [i for i in doc["images"] if i["setup"] == "C5-night" and i["app"] == "stock"]
    for item in doc["images"]:
        (folder / item["file"]).parent.mkdir(parents=True, exist_ok=True)
        (folder / item["file"]).write_bytes((sessions[0] / item["file"]).read_bytes())
    bad = doc["images"][1]["file"]
    Image.new("RGB", (900, 600), (128, 128, 128)).save(folder / bad)
    (folder / "session.json").write_text(json.dumps(doc))
    b = ba.analyse_sessions([folder], tmp_path / "out", {}, None, MISSING_TUNED)
    assert [n["file"] for n in b["notAnalysed"]] == [bad]
    assert "chart not found" in b["notAnalysed"][0]["reason"] and "ColorChecker not found" in b["notAnalysed"][0]["reason"]
    assert b["cells"]["snrS"]["C5-night"]["stock"]["n"] == 2 and b["cells"]["mtf50Mm"]["C5-night"]["stock"]["n"] == 2
    assert any("2 of 3" in f for f in b["flags"])
    with pytest.raises(ValueError, match="nothing.jpg"):
        ba.analyse_sessions([folder], tmp_path / "out", {"fiducials": {"nothing.jpg": [(0, 0)] * 4}}, None, MISSING_TUNED)


def _write_session(folder, session, images, marks=()):
    """images: (setup, app, n, path relative to the folder, kind)."""
    folder.mkdir(parents=True, exist_ok=True)
    doc = {"schemaVersion": 1, "session": session, "startMs": 1_700_000_000_000, "fingerprint": "SYNTHETIC", "versions": {}, "packages": {},
           "marks": list(marks), "images": [{"_id": 100 + k, "setup": s, "app": a, "n": n, "file": f, "kind": kind}
                                            for k, (s, a, n, f, kind) in enumerate(images)]}
    (folder / "session.json").write_text(json.dumps(doc))
    return folder


def _save(folder, name, rgb):
    (folder / "images").mkdir(parents=True, exist_ok=True)
    Image.fromarray(np.rint(np.clip(rgb, 0, 1) * 255).astype(np.uint8)).save(folder / "images" / name, quality=100, subsampling=0)
    return f"images/{name}"


def test_dynamic_range_and_window(tmp_path):
    folder = tmp_path / "B2"
    rng = np.random.default_rng(1)
    scene, _ = wedge_scene()
    linear = np.asarray(colour.srgb_decode(scene / 255))
    dng = np.kron(np.rint(60000 * linear), np.ones((2, 2)))
    (folder / "images").mkdir(parents=True)
    write_dng(folder / "images" / "cal.dng", dng)
    images = [("WEDGE-CAL", "edgecam", 1, "images/cal.dng", "raw")]
    half = linear.shape[1] // 2
    for app, gain in (("edgecam", 0.9), ("stock", 3.6)):
        lit = linear.copy() * gain
        lit[:, half:] /= 8
        for n in (1, 2):
            noisy = colour.srgb_encode(np.clip(lit + rng.normal(0, 0.002, lit.shape), 0, 1))
            images.append(("DR", app, n, _save(folder, f"dr_{app}_{n}.jpg", np.repeat(np.asarray(noisy)[..., None], 3, axis=2)), "photo"))
    mark = {"setup": "DR", "atMs": 1, "lux": 1000.0, "luxDark": 125.0, "phase": "before"}
    b = ba.analyse_sessions([_write_session(folder, "B2", images, [mark])], tmp_path / "out", {}, None, MISSING_TUNED)
    cells = b["cells"]
    assert cells["clippedSteps"]["DR"]["edgecam"]["median"] == 0 and cells["clippedSteps"]["DR"]["stock"]["median"] == 6
    assert cells["dr1"]["DR"]["edgecam"]["median"] > 8
    assert _outcome(b, "clippedSteps", "DR", "edgecam", "stock") == "win"
    no_lux = ba.analyse_sessions([_write_session(folder, "B2", images)], tmp_path / "out", {}, None, MISSING_TUNED)
    assert any(m["metric"] == "dr1" and "lux" in m["reason"] for m in no_lux["notMeasured"])


def test_window_uses_the_common_region(tmp_path):
    """The second picture shows 10% less at the left; a bright strip only the first one shows must not count."""
    folder, rng = tmp_path / "B2", np.random.default_rng(2)
    scene = np.kron(rng.uniform(0.2, 0.7, (60, 80)), np.ones((6, 6)))
    scene[100:136, 200:248] = 1.0
    scene[:, :20] = 1.0
    images = []
    for app, x0 in (("edgecam", 0), ("gcam", 48)):
        rgb = np.repeat(scene[:, x0:][..., None], 3, axis=2)
        images += [("WINDOW", app, n, _save(folder, f"{app}{n}.jpg", rgb), "photo") for n in (1, 2)]
    b = ba.analyse_sessions([_write_session(folder, "B2", images)], tmp_path / "out", {}, None, MISSING_TUNED)
    cell = b["cells"]["clippedFraction"]["WINDOW"]
    assert cell["edgecam"]["median"] == pytest.approx(cell["gcam"]["median"], abs=1e-3)
    assert cell["edgecam"]["median"] == pytest.approx(36 * 48 / (0.96 * 432 * 0.96 * 360), rel=0.05)


def _thermal(folder, rates, seconds=(60, 910, 910, 910)):
    rows, t = ["elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal"], 0
    for phase, (n, rate) in enumerate(zip(seconds, rates)):
        rows += [f"{t + s},{phase},0,0.5,{30 + rate * s / 60:.3f},," for s in range(0, n + 1, 10)]
        t += n + 1
    (folder / "thermal").mkdir(parents=True, exist_ok=True)
    (folder / "thermal" / "2026-01-01_00-00-00.csv").write_text("\n".join(rows) + "\n")


def test_astro_session(tmp_path):
    folder, rng = tmp_path / "B4", np.random.default_rng(5)
    xy = np.array([(20 + 40 * i, 20 + 40 * j) for i in range(10) for j in range(8)]) + rng.uniform(-6, 6, (80, 2))
    flux = rng.uniform(1.0, 3.0, 80)
    images = []
    for app, keep in (("edgecam", 80), ("stock", 40)):
        for n in (1, 2):
            sky = 0.03 + rng.normal(0, 0.002, (330, 410)) + synth_sky.render_stars((330, 410), xy[:keep], flux[:keep], 3.0)
            rgb = np.repeat(np.asarray(colour.srgb_encode(np.clip(sky, 0, 1)))[..., None], 3, axis=2)
            images.append(("ASTRO-SKY", app, n, _save(folder, f"sky_{app}{n}.jpg", rgb), "photo"))
        dark = np.asarray(colour.srgb_encode(np.clip(0.02 + rng.normal(0, 0.003, (200, 200, 3)), 0, 1)))
        for k in range(0 if app == "edgecam" else 12):
            dark[15 * k + 10, 100] = 0.9
        Image.fromarray(np.rint(dark * 255).astype(np.uint8)).save(folder / "images" / f"cap_{app}.png")
        images.append(("ASTRO-CAP", app, 1, f"images/cap_{app}.png", "photo"))
    _thermal(folder, (0, 0.1, 0.3, 0.1), seconds=(60, 910, 910, 500))
    session = _write_session(folder, "B4", images)
    jobs = tmp_path / "jobs"
    jobs.mkdir()
    cap = next(i for i in json.loads((session / "session.json").read_text())["images"] if i["setup"] == "ASTRO-CAP" and i["app"] == "edgecam")
    raw = np.rint(64 + rng.normal(0, 2, (1, 256, 256)))
    raw.reshape(-1)[rng.permutation(65536)[:9]] += 300
    write_burst_folder(tmp_path / "bursts" / "b1", raw.astype(np.uint16), 100, 1000)
    _job(jobs, "j1", cap["_id"], 1, input={"kind": "folder", "folder": "/data/files/bursts/b1"})
    b = ba.analyse_sessions([session], tmp_path / "out", {}, None, MISSING_TUNED, jobs_dir=jobs)
    assert _outcome(b, "starCount", "ASTRO-SKY", "edgecam", "stock") == "win"
    assert b["cells"]["hotAfter"]["ASTRO-CAP"]["stock"]["median"] == 12 and b["cells"]["hotAfter"]["ASTRO-CAP"]["edgecam"]["median"] == 0
    assert _outcome(b, "hotAfter", "ASTRO-CAP", "edgecam", "stock") == "win"
    assert b["hotPixelsBefore"] == {"count": 9, "reason": None}
    rise = b["cells"]["tempRise"]["THERMAL"]
    assert rise["edgecam"]["median"] == pytest.approx(1.5, abs=0.05) and rise["stock"]["median"] == pytest.approx(4.5, abs=0.05)
    assert "gcam" not in rise and any(m["metric"] == "tempRise" and m["app"] == "gcam" and "15 minutes" in m["reason"] for m in b["notMeasured"])


def _record(setup, app, n, **values):
    return {"setup": setup, "app": app, "n": n, "file": f"{app}{n}.jpg", "analysed": True, "reason": None, "values": values}


def test_keeper_and_ghosts():
    records = [_record("C5-night", app, n, mtf50Mm=1.0) for app in APPS for n in (1, 2, 3)]
    records += [_record("KEEPER", "edgecam", n, mtf50Mm=0.9 if n <= 15 else 0.7) for n in range(1, 21)]
    for n in range(1, 21):
        r = _record("KEEPER", "stock", n, mtf50Mm=0.9)
        if n > 10:
            r = {**r, "analysed": False, "reason": "chart not found", "values": {}}
        records.append(r)
    records += [_record("KEEPER", "gcam", n, mtf50Mm=0.9) for n in range(1, 18)]
    review = {"ghosts": {"GHOST-NIGHT": {"edgecam": [0] * 10, "stock": [1] * 10, "gcam": [0] * 9}}, "keep": {"edgecam": [True] * 18 + [False] * 2}}
    cells, reasons, extra = ba.group_cells(records, SETUPS, review)
    assert cells["keeper"]["KEEPER"]["edgecam"].values == [15] and cells["keeper"]["KEEPER"]["stock"].values == [10]
    assert "gcam" not in cells["keeper"]["KEEPER"] and "17 of 20" in reasons["keeper", "KEEPER", "gcam"]
    assert cells["ghosts"]["GHOST-NIGHT"]["edgecam"].values == [0] and cells["ghosts"]["GHOST-NIGHT"]["stock"].values == [10]
    assert "9 of 10" in reasons["ghosts", "GHOST-NIGHT", "gcam"]
    assert extra["keepManual"] == {"edgecam": [18, 20]}
    assert [k["reason"] for k in extra["notKept"] if k["app"] == "stock"] == ["chart not found"] * 10
    single = ba.group_cells([_record("C100-1x", "gcam", 1, mtf50Mm=1.0)], SETUPS, None)
    assert "gcam" not in single[0].get("mtf50Mm", {}).get("C100-1x", {}) and "1 of 3" in single[1]["mtf50Mm", "C100-1x", "gcam"]


def _job(folder, name, image_id, version, **more):
    (folder / f"{name}.json").write_text(json.dumps({"schemaVersion": 1, "jobId": name, "mode": "hdr", "calibration": "cal-1",
        "outputUri": f"content://media/external/images/media/{image_id}", "tunedParamsVersion": version, **more}))


@pytest.fixture
def tuned(monkeypatch, tmp_path):
    """Stands in for tuned_params.py, which another task adds."""
    monkeypatch.setattr(ba, "tuned_params", types.SimpleNamespace(load=lambda p: json.loads(pathlib.Path(p).read_text())))
    path = tmp_path / "tuned.json"
    path.write_text(json.dumps({"schemaVersion": 1, "version": 1, "modes": {}}))
    return path


def test_tuned_version_mismatch(tuned, tmp_path, capsys):
    session = _write_session(tmp_path / "B1", "B1", [("C100-1x", "edgecam", 1, "images/a.jpg", "photo"), ("C100-1x", "stock", 1, "images/b.jpg", "photo")])
    jobs = tmp_path / "jobs"
    jobs.mkdir()
    _job(jobs, "job-7", 100, 0)
    args = ["--sessions", str(session), "--jobs", str(jobs), "--tuned", str(tuned), "--out", str(tmp_path / "out"), "--json", str(tmp_path / "bench.json")]
    assert bench_analyse.main(args) == 3
    message = capsys.readouterr().err
    assert "job-7" in message and "version 1" in message and not (tmp_path / "bench.json").exists()
    _job(jobs, "job-7", 100, 1)
    assert ba.check_tuned_version([session], jobs, tuned) is None
    _job(jobs, "job-7", 555, 1)
    assert "no job record" in ba.check_tuned_version([session], jobs, tuned)


def test_tuned_module_missing(monkeypatch, tmp_path):
    monkeypatch.setattr(ba, "tuned_params", None)
    assert ba.check_tuned_version([], tmp_path, tmp_path / "t.json") == "tuned params module missing"


def test_cli_usage(tmp_path):
    cli = [sys.executable, str(TOOLS / "bench_analyse.py")]
    assert subprocess.run(cli, capture_output=True).returncode == 2
    assert ba.parse_points("a.jpg=1,2,3,4,5,6,7,8") == ("a.jpg", [(1.0, 2.0), (3.0, 4.0), (5.0, 6.0), (7.0, 8.0)])
    with pytest.raises(ValueError, match="a.jpg"):
        ba.parse_points("a.jpg=1,2,3")

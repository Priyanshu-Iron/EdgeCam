"""The report from a hand-made analysis. Every number is made up."""
import json
import pathlib
import subprocess
import sys

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import bench_compare as bc, m7_render

LOSS = "EdgeCam loses to GCam on SNR (scene-referred) at C1-night by 2.1 dB."


def _cell(*values):
    return {"values": list(values), **bc.summarise(bc.Cell(list(values)))}


def _bench():
    win = {"metric": "snrS", "condition": "C1-night", "a": "edgecam", "b": "stock", "outcome": "win", "margin": 3.0, "unit": "dB",
           "sentence": "EdgeCam beats the stock camera on SNR (scene-referred) at C1-night by 3 dB."}
    loss = {**win, "b": "gcam", "outcome": "loss", "margin": 2.1, "sentence": LOSS}
    other = {**win, "a": "stock", "b": "gcam", "outcome": "loss", "margin": 5.1, "sentence": "The stock camera loses to GCam on SNR."}
    verdict = {"verdict": "mixed", "wins": 1, "losses": 1, "ties": 0, "primary": "tie"}
    return {
        "schemaVersion": 1,
        "setup": {"fingerprints": ["SYNTHETIC/phone"], "versions": {"edgecam": ["0.7"], "stock": ["1.0"], "gcam": ["9.9"]}, "calibration": ["cal-1"],
                  "sessions": [{"session": "B1", "date": "2026-01-01", "folder": "B1"}], "checkerReference": "reference X",
                  "lux": [{"setup": "C1-night", "session": "B1", "phase": "before", "lux": 1.0, "luxDark": None}]},
        "tunedParams": {"version": 1, "sha256": "abc123", "error": None},
        "cells": {"snrS": {"C1-night": {"edgecam": _cell(20.0, 20.1, 20.2), "stock": _cell("crushed", "crushed", "crushed"), "gcam": _cell(22.1, 22.2, 22.3)}}},
        "information": {}, "comparisons": [win, loss, other],
        "modes": {m: {o: verdict for o in ("stock", "gcam")} for m in bc.MODES},
        "success": {"verdict": "not decided", "reasons": ["Astro against GCam: not decided"]},
        "notMeasured": [{"metric": "starCount", "condition": "ASTRO-SKY", "app": "gcam", "reason": "no photos of ASTRO-SKY"}],
        "notAnalysed": [{"setup": "C1-night", "app": "stock", "n": 2, "file": "images/x|y.jpg", "reason": "chart not found"}],
        "residualFlags": [], "flags": ["a flag"], "images": [], "notKept": [], "keepManual": {}, "thermal": [],
        "hotPixelsBefore": {"count": None, "reason": "no input burst"}, "previews": "previews"}


def test_render_sections():
    notes = "Looks *fine* to me.\n\n- a | b\n"
    text = m7_render.render(_bench(), None, notes)
    assert text.startswith("# M7 report")
    order = ["## Verdict", "### Where EdgeCam loses", LOSS, "## Setup", "abc123", "## Tuning", "## SNR", "## Not measured", "no photos of ASTRO-SKY",
             "## Not analysed", "## Visual notes", notes.strip()]
    places = [text.index(s) for s in order]
    assert places == sorted(places)
    loses = text[text.index("### Where EdgeCam loses"):text.index("## Setup")]
    assert loses.count("\n- ") == 1 and "stock camera loses" not in loses
    assert "| Mode |" in text and "not decided" in text[:text.index("### Where")]
    assert "crushed" in text and "20.1" in text and "x\\|y.jpg" in text
    assert "not been run" in text[text.index("## Tuning"):text.index("## SNR")]


def test_render_without_losses():
    b = _bench()
    b["comparisons"] = b["comparisons"][:1]
    text = m7_render.render(b, None, None)
    assert "no measured metric" in text[text.index("### Where"):text.index("## Setup")]


def test_render_tuning():
    tuning = {"modes": {"hdr": {"heldOut": "accepted", "stages": [{"stage": 1, "candidates": [{"overlay": {"merge.temporalStrength": 8}, "snr": 30.5}]}]}}}
    text = m7_render.render(_bench(), tuning, None)
    part = text[text.index("## Tuning"):text.index("## SNR")]
    assert "accepted" in part and "merge.temporalStrength" in part and "30.5" in part


def test_report_cli(tmp_path):
    (tmp_path / "bench.json").write_text(json.dumps(_bench()))
    (tmp_path / "tuning.json").write_text("{}")
    (tmp_path / "notes.md").write_text("a note\n")
    cli = [sys.executable, str(TOOLS / "m7_report.py"), "--bench", str(tmp_path / "bench.json"), "--tuning", str(tmp_path / "tuning.json"),
           "--notes", str(tmp_path / "notes.md"), "--report", str(tmp_path / "r" / "report.md")]
    r = subprocess.run(cli, capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    assert (tmp_path / "r" / "report.md").read_text().startswith("# M7 report")
    r = subprocess.run(cli[:2] + ["--bench", str(tmp_path / "none.json"), *cli[4:]], capture_output=True, text=True)
    assert r.returncode == 1 and "none.json" in r.stderr

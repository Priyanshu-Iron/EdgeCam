import json
import pathlib
import re
import subprocess
import sys

import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import shot_list

IDS = ["T50", "T10", "T3", "C100-1x", "C100-2x", "C20-photo", "C5-photo", "C5-night", "C1-photo", "C1-night", "WEDGE-CAL", "DR", "WINDOW",
       "GHOST-PHOTO", "GHOST-NIGHT", "KEEPER", "ASTRO-SKY", "ASTRO-CAP", "THERMAL"]


def test_load_and_counts():
    sessions, setups = shot_list.load()
    assert [s.id for s in sessions] == ["T", "B1", "B2", "B3", "B4"] and [s.id for s in setups] == IDS
    counts = shot_list.expected_counts
    assert counts("B1") == {"edgecam": 21, "stock": 21, "gcam": 21} and counts("B3") == {"edgecam": 40, "stock": 40, "gcam": 40}
    assert counts("B2") == {"edgecam": 8, "stock": 6, "gcam": 6} and counts("T") == {"edgecam": 24, "stock": 0, "gcam": 0}
    assert [s.marks for s in sessions] == [True, True, True, True, False]
    by_id = {s.id: s for s in setups}
    assert all(by_id[i].distance_cm == 100 for i in IDS[:3]) and all(by_id[i].distance_cm == 80 for i in IDS[3:10])
    assert by_id["C5-night"].lux == [5] and len(by_id["DR"].lux) == 2


def test_app_order():
    assert shot_list.app_order(0) == ["edgecam", "stock", "gcam"]
    assert shot_list.app_order(1) == ["stock", "gcam", "edgecam"]
    assert shot_list.app_order(4) == ["stock", "gcam", "edgecam"]


def test_modes_named():
    by_id = {s.id: s for s in shot_list.load()[1]}
    assert by_id["C5-night"].modes == {"stock": "Night Vision", "gcam": "Night Sight", "edgecam": "Night"}
    assert by_id["C100-2x"].modes["edgecam"] == "SUPER RES 2x"
    assert by_id["ASTRO-CAP"].keep_input_burst is True and by_id["WEDGE-CAL"].raw is True
    assert by_id["T50"].keep_input_burst is True and by_id["T50"].modes["stock"] is None
    assert [s.id for s in by_id.values() if s.raw] == ["WEDGE-CAL"]


def test_thermal_order_is_fixed():
    """Phases 1 to 3 of the thermal log are read as EdgeCam, stock, GCam, so this setup does not rotate."""
    text = shot_list.render_markdown(*shot_list.load())
    part = text[text.index("### THERMAL"):]
    lines = re.findall(r"^- \[ \] (\S+)", part, re.M)
    assert lines == ["EdgeCam", "Stock", "GCam"]


@pytest.mark.parametrize("change, message", [
    (lambda d: d["setups"].append(dict(d["setups"][0])), "duplicate setup id T50"),
    (lambda d: d["setups"][3]["shots"].update(pixel=3), "unknown app pixel"),
    (lambda d: d["setups"][3]["shots"].update(stock=-1), "C100-1x"),
    (lambda d: d["setups"][3].update(session="B9"), "B9"),
    (lambda d: d["setups"][3]["modes"].update(stock=None), "C100-1x"),
    (lambda d: d["setups"][3].pop("notes"), "notes"),
])
def test_validation(tmp_path, change, message):
    doc = json.loads(shot_list.DEFAULT.read_text())
    change(doc)
    (tmp_path / "s.json").write_text(json.dumps(doc))
    with pytest.raises(ValueError, match=message):
        shot_list.load(tmp_path / "s.json")


def test_markdown_current(tmp_path):
    cli = [sys.executable, str(TOOLS / "make_shot_list.py")]
    r = subprocess.run(cli + ["--check"], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    text = (TOOLS.parent / "docs" / "M7-shot-list.md").read_text()
    for word in ("B1", "C1-night", "Identification shots", "Lux log", "80 cm", "Next phase"):
        assert word in text
    setups = shot_list.load()[1]
    assert text.count("- [ ]") == sum(n > 0 for s in setups for n in s.shots.values())
    for s in setups:
        part = text[text.index(f"### {s.id}:"):].split("\n### ")[0]
        for app, n in s.shots.items():
            assert (f"- [ ] {shot_list.APP_LABELS[app]} " in part) == (n > 0)
    stale = tmp_path / "stale.md"
    stale.write_text(text + "x")
    assert subprocess.run(cli + ["--check", "--out", str(stale)], capture_output=True).returncode == 1

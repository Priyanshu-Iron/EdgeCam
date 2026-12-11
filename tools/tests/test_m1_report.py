import copy
import pathlib
import sys

import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import calib_store, m1_report_render as render_mod  # noqa: E402
import m1_report  # noqa: E402

FIXTURE = pathlib.Path(__file__).resolve().parents[2] / "testdata" / "calibration_v1" / "0"
PROVISIONAL = "Provisional: fitted from the M0 probe bursts, not from a calibration run."


@pytest.fixture(scope="module")
def store():
    return calib_store.read_store(FIXTURE)


def row_cells(table, iso):
    rows = [ln for ln in table.splitlines() if ln.startswith("|")]
    hits = [[c.strip() for c in ln.strip("|").split("|")] for ln in rows if ln.strip("|").split("|")[0].strip() == str(iso)]
    assert len(hits) == 1, f"expected one row for ISO {iso}"
    return hits[0]


def test_noise_table_rows_checked_per_cell(store):
    doc = store[0]
    table = render_mod.noise_table(doc)
    header = [c.strip() for c in table.splitlines()[0].strip("|").split("|")]
    assert header[0] == "ISO" and len(header) == 6
    r1600 = row_cells(table, 1600)
    assert [x.strip() for x in r1600[1].split(",")] == ["1.6", "1.7", "1.8", "1.9"]
    assert r1600[3] == "fair" and r1600[4] == "0.47" and r1600[5] == "1.25"
    r100 = row_cells(table, 100)
    assert [x.strip() for x in r100[1].split(",")][0] == "0.1"
    assert r100[3] == "good" and "fair" not in "".join(r100)


def test_skipped_lines(store):
    lines = render_mod.skipped_lines(store[0])
    assert len(lines) == 2
    assert sum("no ColorChecker available" in ln for ln in lines) == 1
    assert any(ln.startswith("colour") for ln in lines)


def test_render_sections_in_order(store):
    doc, hot, _ = store
    text = render_mod.render(doc, hot, None)
    assert "Provisional" not in text
    heads = ["Noise model", "Correlated noise", "Hot pixels", "Lens shading", "HAL hot pixel correction", "Skipped"]
    pos = [text.index(f"## {h}") for h in heads]
    assert pos == sorted(pos)
    assert text.index("## Source") < pos[0]


def test_render_provisional_first_line(store):
    doc = copy.deepcopy(store[0])
    doc["source"] = "m0-probe-bursts"
    text = render_mod.render(doc, store[1], None)
    lines = text.splitlines()
    assert lines[0].startswith("# ")
    assert [ln for ln in lines[1:] if ln.strip()][0] == PROVISIONAL


def test_render_plot_links(store):
    text = render_mod.render(store[0], store[1], "m1")
    assert "![](m1/noise_iso100.png)" in text and "![](m1/shading_row.png)" in text
    assert "![" not in render_mod.render(store[0], store[1], None)


def test_plots_names(store, tmp_path):
    doc, hot, gains = store
    paths = render_mod.plots(doc, hot, gains, tmp_path)
    assert [p.name for p in paths] == ["noise_iso100.png", "noise_iso1600.png", "noise_shape.png", "hot_rates.png",
                                       "shading_row.png"]
    assert all(p.exists() and p.stat().st_size > 0 for p in paths)


def test_cli(tmp_path):
    out = tmp_path / "r.md"
    assert m1_report.main([str(FIXTURE), "--out", str(out), "--plots", str(tmp_path / "pl")]) == 0
    assert out.read_text().startswith("# ")
    assert (tmp_path / "pl" / "noise_shape.png").exists()


def test_hal_ratio_above_one_is_explained(store):
    doc = copy.deepcopy(store[0])
    assert "halRatio above 1" not in render_mod.render(doc, None, None)
    doc["noise"]["isos"][1]["halRatio"] = 1.03
    text = render_mod.render(doc, None, None)
    assert "halRatio above 1 (ISO 1600) means the measured variance is at or above the HAL's noise profile" in text
    assert "does not show whether the HAL denoises" in text and "Below 1" not in text


def test_cli_with_runs_plots_binned_points(tmp_path, monkeypatch):
    import calibrate
    from edgecam_tools import synth_calibration
    truth = {"cfa": "GBRG", "isos": [100, 1600], "a": [0.1, 1.6], "b": [0.5, 8.0], "vignette_k": 0.75,
             "hal_corner_gain": 3.5, "hot": [(26, 26, 5.0, 8.0)], "ladder_exposures_ns": [10_000_000, 250_000_000],
             "hq_suppresses": True}
    run = synth_calibration.write_synthetic_run(tmp_path / "runs", truth)
    store_dir = tmp_path / "store"
    assert calibrate.main(["--runs", str(run), "--out", str(store_dir), "--overrides", str(tmp_path / "o.json")]) == 0
    seen = {}
    real = render_mod.plots

    def spy(doc, hot, gains, out_dir, binned=None):
        seen["binned"] = binned
        return real(doc, hot, gains, out_dir, binned)

    monkeypatch.setattr(render_mod, "plots", spy)
    out = tmp_path / "r.md"
    assert m1_report.main([str(store_dir / "0"), "--out", str(out), "--plots", str(tmp_path / "pl"),
                           "--runs", str(run)]) == 0
    assert sorted(seen["binned"]) == [100, 1600]
    for iso, chans in seen["binned"].items():
        assert len(chans) == 4
        for s, v in chans:
            assert len(s) >= 3 and len(s) == len(v)
    m1_report.main([str(store_dir / "0"), "--out", str(out), "--plots", str(tmp_path / "pl2")])
    assert seen["binned"] is None


def _decision(text):
    return next(ln for ln in text.splitlines() if ln.startswith("- Decision:"))


@pytest.mark.parametrize("applied,needle,absent", [
    (None, "inconclusive", ("raw not shaded", "raw is shaded")),
    (False, "raw not shaded", ("inconclusive",)),
    (True, "raw is shaded", ("inconclusive",)),
])
def test_shading_decision_three_way(store, applied, needle, absent):
    # I2: a null rawShadingApplied (D7 inconclusive) must read as inconclusive, never as a definite answer.
    doc = copy.deepcopy(store[0])
    doc["shading"]["rawShadingApplied"] = applied
    if applied is None:
        doc["shading"]["reason"] = "raw and HAL corner ratios disagree"
    line = _decision(render_mod.render(doc, None, None))
    assert needle in line, line
    assert not any(a in line for a in absent), line
    if applied is None:
        assert "raw and HAL corner ratios disagree" in line and "not applied" in line, line

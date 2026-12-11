import json
import os
import pathlib
import re
import shutil
import subprocess
import sys

import pytest

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import burst, synth_burst  # noqa: E402

REPO = TOOLS.parent
SCRIPT = TOOLS / "evaluate_pipeline.py"

needs_time_l = pytest.mark.skipif(not os.path.exists("/usr/bin/time") or sys.platform != "darwin",
                                  reason="macOS /usr/bin/time -l required")

FAKE_CLI = '''#!{python}
"""Stand-in for pipeline-cli: temporal mean of the frames, written as the merged DNG and a report.json."""
import json, sys
from pathlib import Path
import numpy as np
sys.path.insert(0, {tools!r})
import tifffile
from edgecam_tools import burst

args = sys.argv[1:]
folder, out = Path(args[0]), Path(args[args.index("--out") + 1])
if "--params" in args and not Path(args[args.index("--params") + 1]).is_file():
    sys.exit(2)
if (folder / "burst.json").exists() is False:
    print("invalid burst", file=sys.stderr)
    sys.exit(3)
m = burst.load_manifest(folder)
n = min(len(m["frames"]), int(args[args.index("--max-frames") + 1]) if "--max-frames" in args else 99)
frames = np.stack([burst.read_dng(folder / f["file"]).astype(np.float64) for f in m["frames"][:n]])
black = m["frames"][0]["blackLevel"][0]
white = m["frames"][0]["whiteLevel"]
mean = frames.mean(0) - black
out.mkdir(parents=True, exist_ok=True)
data = np.clip(np.rint(mean / (white - black) * 65535), 0, 65535).astype(np.uint16)
tifffile.imwrite(out / "merged.dng", data, photometric="cfa",
                 extratags=[(33421, 3, 2, (2, 2), True), (33422, 1, 4, bytes([1, 2, 0, 1]), True)])
(out / "report.json").write_text(json.dumps({{
    "referenceIndex": 0, **({{}} if "--omit-frames" in sys.argv else {{"framesUsed": list(range(n))}}),
    "alignment": [{{"medianResidualRatio": 1.0 + 0.1 * i, "p90ResidualRatio": 1.5 + 0.1 * i}} for i in range(n - 1)],
    "timingsMs": {{"total": 42.0}}, "trackedPeakBytes": 123456789}}))
'''


@pytest.fixture
def fake_cli(tmp_path):
    p = tmp_path / "fake-cli"
    p.write_text(FAKE_CLI.format(python=sys.executable, tools=str(TOOLS)))
    p.chmod(0o755)
    return p


def run_script(cli, out, report, calibration, bursts, *extra, env=None):
    cmd = [sys.executable, str(SCRIPT), "--cli", str(cli), "--out", str(out), "--report", str(report)]
    cmd += ["--calibration", str(calibration)] if calibration else ["--no-calibration"]
    cmd += list(extra) + [str(b) for b in bursts]
    e = dict(os.environ, EDGECAM_DATA=str(out / "nodata"))
    e.update(env or {})
    return subprocess.run(cmd, capture_output=True, text=True, env=e)


@needs_time_l
def test_flat_burst_row_with_fake_cli(tmp_path, fake_cli):
    flat = synth_burst.write_synthetic_burst(tmp_path / "bursts" / "flat1", frames=8, flat=True)
    cal = synth_burst.write_matching_calibration(tmp_path / "cal" / "0")
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", cal, [flat], "--flat", str(flat))
    assert r.returncode == 0, r.stderr
    text = (tmp_path / "eval.md").read_text()
    assert str(cal) in text.splitlines()[0]
    rows = [ln for ln in text.splitlines() if ln.startswith("| flat1")]
    assert len(rows) == 1
    cells = [c.strip() for c in rows[0].strip("|").split("|")]
    assert 2.0 < float(cells[2]) < 4.0
    assert float(cells[3]) == pytest.approx(2.83, abs=0.01)
    assert cells[6] != "n/a" and cells[8] != "n/a"          # wall time and peak memory measured
    assert cells[7] == "42" and cells[9] == "123"            # timingsMs.total, trackedPeakBytes
    assert cells[4] == "1.30" and cells[5] == "2.10"         # median of 1.0..1.6, max p90
    assert cells[10] == "meets gate" and cells[11] == "meets gate"


@needs_time_l
def test_textured_burst_uses_flattest_patches(tmp_path, fake_cli):
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "handheld", frames=8, shifts=[(0, 0)] * 8)
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [b])
    assert r.returncode == 0, r.stderr
    text = (tmp_path / "eval.md").read_text()
    assert text.splitlines()[0].endswith("none")
    row = next(ln for ln in text.splitlines() if ln.startswith("| handheld"))
    assert "n/a" not in row.split("|")[3]


@needs_time_l
def test_flat_from_device_profile(tmp_path, fake_cli):
    flat = synth_burst.write_synthetic_burst(tmp_path / "bursts" / "flatA", flat=True)
    data = tmp_path / "data"
    (data / "profile").mkdir(parents=True)
    (data / "profile" / "device_profile.json").write_text(json.dumps(
        {"cameras": {"0": {"tests": {"rawIsClean": {"evidence": {"flatBursts": ["flatA"]}}}}}}))
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [flat], env={"EDGECAM_DATA": str(data)})
    assert r.returncode == 0, r.stderr
    assert "(flat)" in (tmp_path / "eval.md").read_text()


@needs_time_l
def test_failed_cli_is_a_failed_row_and_nonzero_exit(tmp_path, fake_cli):
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "ok", frames=3)
    bad = tmp_path / "b" / "broken"
    bad.mkdir()
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [b, bad])
    assert r.returncode == 1
    text = (tmp_path / "eval.md").read_text()
    assert re.search(r"\| broken \| FAILED: exit 3", text)
    assert "| ok |" in text


@needs_time_l
def test_append_section_keeps_existing_report(tmp_path, fake_cli):
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "one", frames=3)
    report = tmp_path / "eval.md"
    assert run_script(fake_cli, tmp_path / "out", report, None, [b]).returncode == 0
    first = report.read_text()
    assert run_script(fake_cli, tmp_path / "out2", report, None, [b], "--append-section", "Night params").returncode == 0
    text = report.read_text()
    assert text.startswith(first)
    assert "\n## Night params\n" in text
    assert text.count("| one |") == 2


def real_cli():
    env = os.environ.get("EDGECAM_PIPELINE_CLI")
    for c in ([pathlib.Path(env)] if env else []) + [REPO / "pipeline" / "build" / "host" / "pipeline-cli"]:
        if c.is_file():
            return c
    return None


@needs_time_l
def test_real_cli_flat_burst_noise_reduction(tmp_path):
    cli = real_cli()
    if cli is None:
        pytest.skip("pipeline-cli not built (pipeline/build/host/pipeline-cli or $EDGECAM_PIPELINE_CLI)")
    flat = synth_burst.write_synthetic_burst(tmp_path / "bursts" / "flat1", frames=8, flat=True)
    cal = synth_burst.write_matching_calibration(tmp_path / "cal" / "0")
    r = run_script(cli, tmp_path / "out", tmp_path / "eval.md", cal, [flat], "--flat", str(flat))
    assert r.returncode == 0, r.stderr
    text = (tmp_path / "eval.md").read_text()
    assert str(cal) in text.splitlines()[0]
    row = next(ln for ln in text.splitlines() if ln.startswith("| flat1"))
    cells = [c.strip() for c in row.strip("|").split("|")]
    assert 2.0 < float(cells[2]) < 4.0
    assert cells[6] != "n/a" and cells[8] != "n/a"


@needs_time_l
def test_dng_gain_map_visible_to_python(tmp_path):
    cli = real_cli()
    if cli is None:
        pytest.skip("pipeline-cli not built")
    b = synth_burst.write_synthetic_burst(tmp_path / "b", frames=3)
    # Shading needs a measured calibration with a gain grid.
    import numpy as np
    from edgecam_tools import calib_store
    cal = synth_burst.write_matching_calibration(tmp_path / "cal" / "0")
    doc, _, _ = calib_store.read_store(cal)
    doc["shading"].update({"status": "measured", "reason": None, "rawShadingApplied": False,
                           "rawCornerToCentre": [0.5] * 4, "halMapCornerToCentre": [1.0] * 4, "iso": 100})
    calib_store.write_store(cal, doc, None, np.full((3, 4, 4), 1.2, dtype="<f4"))
    out = tmp_path / "out"
    r = subprocess.run([str(cli), str(b), "--out", str(out), "--calibration", str(cal)], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    assert json.loads((out / "report.json").read_text())["shading"]["applied"] is True
    assert burst.has_gain_map(out / "merged.dng")


@needs_time_l
def test_report_without_frames_used_gives_na_not_a_number(tmp_path, fake_cli):
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "nokey", frames=8, flat=True)
    wrapper = tmp_path / "wrap-cli"
    wrapper.write_text("#!/bin/sh\nexec " + str(fake_cli) + ' "$@" --omit-frames\n')
    wrapper.chmod(0o755)
    r = run_script(wrapper, tmp_path / "out", tmp_path / "eval.md", None, [b])
    assert r.returncode == 1
    row = next(ln for ln in (tmp_path / "eval.md").read_text().splitlines() if ln.startswith("| nokey"))
    cells = [c.strip() for c in row.strip("|").split("|")]
    assert cells[1] == "n/a (report lacks framesUsed)"
    assert cells[3] == "n/a"


def test_render_never_says_works_and_flags_below_gate():
    from edgecam_tools import metrics
    row = {"burst": "x", "flat": True, "framesUsed": 8, "noiseReduction": 1.2, "idealSqrtN": 2.83, "medianResidual": 3.0}
    text = metrics.render_markdown([row], "none")
    assert "below gate" in text and "works" not in text


@needs_time_l
def test_stale_outputs_are_cleared_before_each_run(tmp_path, fake_cli):
    # A failed run must not read the report.json (or DNG) a previous run left in the same out_dir.
    bad = tmp_path / "b" / "broken"
    bad.mkdir(parents=True)
    out_dir = tmp_path / "out" / "b_broken"
    out_dir.mkdir(parents=True)
    (out_dir / "report.json").write_text(json.dumps({"error": {"code": "internal", "message": "STALE from an old run"}}))
    (out_dir / "merged.dng").write_bytes(b"old")
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [bad])
    assert r.returncode == 1
    text = (tmp_path / "eval.md").read_text()
    assert "STALE" not in text
    assert re.search(r"\| broken \| FAILED: exit 3", text)
    assert not (out_dir / "report.json").exists() and not (out_dir / "merged.dng").exists()


@needs_time_l
def test_near_black_burst_noise_reduction_is_flagged_clip_biased(tmp_path, fake_cli):
    # About 0 DN above black: the merged DNG clips the negative half of the noise at black (spec 6.7) but the reference
    # plane does not, so the high-pass sigma ratio is biased high. The row says so instead of presenting a clean figure.
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "dark", frames=8, mean_dn=0.0, flat=True)
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [b], "--flat", str(b))
    assert r.returncode == 0, r.stderr
    row = next(ln for ln in (tmp_path / "eval.md").read_text().splitlines() if ln.startswith("| dark"))
    cells = [c.strip() for c in row.strip("|").split("|")]
    assert re.match(r"^\d+\.\d\d \(clip-biased: \d+ % of merged samples at black\)$", cells[2]), cells[2]
    assert cells[10] == "n/a (clip-biased)"


@needs_time_l
def test_bright_flat_is_not_flagged(tmp_path, fake_cli):
    b = synth_burst.write_synthetic_burst(tmp_path / "b" / "bright", frames=8, flat=True)
    r = run_script(fake_cli, tmp_path / "out", tmp_path / "eval.md", None, [b], "--flat", str(b))
    assert r.returncode == 0, r.stderr
    row = next(ln for ln in (tmp_path / "eval.md").read_text().splitlines() if ln.startswith("| bright"))
    assert "clip" not in row

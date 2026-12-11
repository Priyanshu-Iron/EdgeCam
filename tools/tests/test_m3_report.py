import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def job(i, path, saved_ms):
    ns = 10_000_000_000 * i
    return dict(schemaVersion=1, jobId=f"{path}{i}", state="done", hotPath=path, createdAtMs=i, ultraHdr=True,
                calibration="store", ringFps=30.0, peakRssBytes=5e8, warnings=["frame 3 dropped"], 
                timings=dict(shutterNs=ns, savedNs=ns + int(saved_ms * 1e6), shutterReadyNs=ns + 500_000_000),
                pipelineReport={"burst": {"cameraId": "0", "make": "motorola", "model": "edge 70"}})


def test_report_end_to_end(tmp_path):
    jobs = tmp_path / "jobs"
    jobs.mkdir()
    for i in range(5):
        for path, ms in (("memory", 3000), ("folder", 3400)):
            (jobs / f"{path}{i}.json").write_text(json.dumps(job(i, path, ms)))
    notes = tmp_path / "notes.txt"
    notes.write_text("static scene, tripod")
    out = tmp_path / "r" / "M3-report.md"
    res = subprocess.run([sys.executable, str(ROOT / "tools" / "m3_report.py"), "--jobs", str(jobs), "--report",
                          str(out), "--notes", str(notes)], capture_output=True, text=True)
    assert res.returncode == 0, res.stderr
    md = out.read_text()
    for s in ("Hot path verdict", "Device and build", "Budgets", "Ultra HDR and calibration",
              "Failures and warnings", "static scene, tripod", "T_folder <= 4000", "3000", "3400",
              "frame 3 dropped | 10", "motorola"):
        assert s in md, s
    assert "| memory |" in md and "| folder |" in md
    assert "folder" in md.split("Hot path verdict")[1].splitlines()[2]


def test_report_default_path_budgets_nonterminal_and_device(tmp_path):
    jobs = tmp_path / "jobs"
    jobs.mkdir()
    for i in range(5):
        for path, ms in (("memory", 3000), ("folder", 9000)):
            (jobs / f"{path}{i}.json").write_text(json.dumps(job(i, path, ms)))
    stuck = job(7, "memory", 3000)
    stuck.update(state="running", jobId="stuck", createdAtMs=99, pipelineReport=None)  # newest, no report
    (jobs / "stuck.json").write_text(json.dumps(stuck))
    out = tmp_path / "M3.md"
    for extra, expect_default in (([], "memory"), (["--default-path", "folder"], "folder")):
        res = subprocess.run([sys.executable, str(ROOT / "tools" / "m3_report.py"), "--jobs", str(jobs), "--report",
                              str(out), *extra], capture_output=True, text=True)
        assert res.returncode == 0, res.stderr
        md = out.read_text()
        budgets = md.split("## Budgets")[1].split("## Hot path verdict")[0]
        assert f"default path only (`{expect_default}`)" in budgets
        assert ("missed by 5000 ms" in budgets) == (expect_default == "folder")
        assert "stuck is running" in md and "motorola" in md
        assert f"### {expect_default} (default path)" in md

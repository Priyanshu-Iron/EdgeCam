import json
import pathlib
import re
import subprocess
import sys

from PIL import Image

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import bench_charts, chart

S = 300 / 25.4


def test_wedge_codes():
    assert bench_charts.wedge_codes() == [255, 230, 208, 188, 169, 152, 137, 123, 111, 99, 89, 80, 71, 63, 56, 50, 44, 39, 34, 29, 25]


def test_render_wedge():
    img = bench_charts.render_wedge_sheet(300)
    assert img.shape == (2480, 3508) and img.dtype == "uint8"

    def at(x, y):
        return img[round(y * S), round(x * S)]

    assert at(12, 12) == 0 and at(40, 40) == 0 and at(*bench_charts.PAPER_PROBE_MM) == 255
    assert at(28.5, 105) == 255 and at(148.5, 105) == 89
    rois = bench_charts.wedge_step_rois_mm()
    assert len(rois) == 21 and rois[10] == (148.5, 105.0, 8.0, 20.0)
    for (cx, cy, w, h), code in zip(rois, bench_charts.wedge_codes()):
        assert (img[round((cy - h / 2) * S):round((cy + h / 2) * S), round((cx - w / 2) * S):round((cx + w / 2) * S)] == code).all()


def test_make_bench_charts(tmp_path):
    r = subprocess.run([sys.executable, str(TOOLS / "make_bench_charts.py"), "--out", str(tmp_path)], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    with Image.open(tmp_path / "wedge.png") as im:
        assert im.size == (3508, 2480)
    pdf = (tmp_path / "wedge.pdf").read_bytes()  # Pillow writes PDF but cannot open it
    assert re.search(rb"/Width 3508\b", pdf) and re.search(rb"/Height 2480\b", pdf)
    box = [float(v) for v in re.search(rb"/MediaBox \[([^\]]*)\]", pdf).group(1).split()]
    assert abs(3508 * 72 / (box[2] - box[0]) - 300) < 0.01 and abs(2480 * 72 / (box[3] - box[1]) - 300) < 0.01
    doc = json.loads((tmp_path / "wedge_layout.json").read_text())
    assert len(doc["stepRoisMm"]) == 21 and doc["codes"] == bench_charts.wedge_codes()
    assert [tuple(p) for p in doc["fiducialsMm"]] == chart.FIDUCIALS_MM

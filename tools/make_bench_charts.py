"""Write the printable wedge sheet for the dynamic range setup (M7 spec 6.5). Print wedge.pdf twice at 100% scale on A4.

make_bench_charts.py --out DIR   writes wedge.png, wedge.pdf (300 dpi, A4 landscape) and wedge_layout.json (positions in mm)
The resolution chart comes from make_sr_chart.py.
"""
import argparse
import json
import sys
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import bench_charts as bc, chart  # noqa: E402

DPI = 300


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args(argv)
    args.out.mkdir(parents=True, exist_ok=True)
    img = Image.fromarray(bc.render_wedge_sheet(DPI))
    img.save(args.out / "wedge.png", dpi=(DPI, DPI))
    img.save(args.out / "wedge.pdf", resolution=DPI, quality=95)
    (args.out / "wedge_layout.json").write_text(json.dumps(
        {"schemaVersion": 1, "label": bc.LABEL, "dpi": DPI, "sheetMm": chart.CHART_MM, "fiducialsMm": chart.FIDUCIALS_MM,
         "stepRoisMm": bc.wedge_step_rois_mm(), "codes": bc.wedge_codes(), "orientationDiscMm": bc.ORIENTATION_DISC_MM,
         "paperProbeMm": bc.PAPER_PROBE_MM}, indent=2) + "\n")
    print(f"wedge sheet -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

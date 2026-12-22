"""Write the printable resolution chart (M5 spec 11.1). Print chart.pdf at 100% scale on A4.

make_sr_chart.py --out DIR   writes chart.png, chart.pdf (300 dpi, A4 landscape) and chart_layout.json (positions in mm)
"""
import argparse
import json
import sys
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import chart  # noqa: E402

DPI = 300


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args(argv)
    args.out.mkdir(parents=True, exist_ok=True)
    img = Image.fromarray(chart.render_chart(DPI))
    img.save(args.out / "chart.png", dpi=(DPI, DPI))
    img.save(args.out / "chart.pdf", resolution=DPI, quality=95)
    (args.out / "chart_layout.json").write_text(json.dumps(
        {"schemaVersion": 1, "label": chart.LABEL, "dpi": DPI, "chartMm": chart.CHART_MM, "fiducialsMm": chart.FIDUCIALS_MM,
         "fiducialSideMm": chart.FIDUCIAL_SIDE_MM, "roisMm": chart.chart_rois_mm(), "beta": chart.chart_beta()}, indent=2) + "\n")
    print(f"chart -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

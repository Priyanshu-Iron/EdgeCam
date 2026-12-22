"""The printed reflection wedge sheet for dynamic range (M7 spec 6.5): A4 landscape with the resolution chart's fiducials."""
import numpy as np

from . import chart
from .colour import srgb_encode

WEDGE_STEPS = 21
WEDGE_STEP_MM = (12.0, 30.0)
WEDGE_X0_MM = 22.5
WEDGE_Y_MM = 105.0
STEP_DENSITY = 0.1
STEP_ROI_MM = (8.0, 20.0)
ORIENTATION_DISC_MM = ((40.0, 40.0), 15.0)  # centre, diameter
PAPER_PROBE_MM = (40.0, 170.0)
LABEL = "EdgeCam M7 wedge v1 - print 2 copies at 100% on A4"


def wedge_codes() -> list[int]:
    """sRGB grey of each step, chosen so step i prints with density about 0.1 i."""
    return [round(255 * float(srgb_encode(10 ** (-STEP_DENSITY * i)))) for i in range(WEDGE_STEPS)]


def _step_centre(i: int) -> float:
    return WEDGE_X0_MM + WEDGE_STEP_MM[0] * (i + 0.5)


def wedge_step_rois_mm() -> list[tuple[float, float, float, float]]:
    """(cx, cy, w, h) of the central part of each step."""
    return [(_step_centre(i), WEDGE_Y_MM, *STEP_ROI_MM) for i in range(WEDGE_STEPS)]


def render_wedge_sheet(dpi: int = 300) -> np.ndarray:
    img = np.full(chart.sheet_shape(dpi), 255.0)
    s = dpi / 25.4
    chart.draw_fiducials(img, dpi)
    (x, y), diameter = ORIENTATION_DISC_MM
    chart.draw_disc(img, dpi, x, y, diameter, 0)
    y0, y1 = (round((WEDGE_Y_MM + d * WEDGE_STEP_MM[1] / 2) * s) for d in (-1, 1))
    for i, code in enumerate(wedge_codes()):
        x0, x1 = (round((WEDGE_X0_MM + WEDGE_STEP_MM[0] * k) * s) for k in (i, i + 1))
        img[y0:y1, x0:x1] = code
    return chart.draw_label(img, dpi, LABEL)

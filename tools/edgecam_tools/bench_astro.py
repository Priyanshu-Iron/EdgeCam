"""Astro rows of the benchmark (M7 spec 7.8): stars through M6's metrics, hot pixels before and after, thermal log phases."""
import csv
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from . import astro_metrics, burst, cfa as cfa_tools, colour, stats
from .components import label

# The M6 names behind star_metrics, repeated in the report.
M6_BINDING = {"module": "edgecam_tools.astro_metrics", "measure": "measure", "count": "star_count", "fwhm": "median_fwhm_px",
              "skyLevel": "sky_level", "skyNoise": "sky_noise"}
HOT_SIGMA, HOT_FLOOR, MAX_HOT_PIXELS = 8.0, 0.01, 9
BACKGROUND_CELL = 64
HEADER = ["elapsed_s", "phase", "thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal"]


def star_metrics(y: np.ndarray, region: tuple[int, int, int, int], scale_to_ref: float) -> dict:
    """M6's stars and sky on a region (x0, y0, x1, y1) of a finished picture's linear luminance. The FWHM is divided by
    scale_to_ref (image px per reference px), so that pictures of different size compare."""
    x0, y0, x1, y1 = region
    m = getattr(astro_metrics, M6_BINDING["measure"])(y[y0:y1, x0:x1], saturation=1.0)
    fwhm = m[M6_BINDING["fwhm"]]
    return {"count": m[M6_BINDING["count"]], "medianFwhmRefPx": None if fwhm is None else fwhm / scale_to_ref,
            "skyLevel": m[M6_BINDING["skyLevel"]], "skyNoise": m[M6_BINDING["skyNoise"]], "m6": M6_BINDING}


def median3x3(a: np.ndarray) -> np.ndarray:
    """Median of each 3x3 window, edge pixels repeated outside. Works in strips so a full-size picture fits in memory."""
    a = np.asarray(a)
    h, w = a.shape
    p = np.pad(a, 1, mode="edge")
    out = np.empty_like(a)
    for top in range(0, h, 256):
        n = min(256, h - top)
        stack = np.stack([p[top + i:top + i + n, j:j + w] for i in range(3) for j in range(3)])
        out[top:top + n] = np.partition(stack, 4, axis=0)[4]
    return out


def _residual_sigma(r: np.ndarray) -> float:
    """Robust sigma (1.4826 MAD) of a residual from a median filter. Pixels that are their own window's median have a residual of
    exactly 0; in a smoothed or 8-bit picture those are so many that they would hide the noise, so they are left out."""
    r = r[r != 0]
    return float(1.4826 * np.median(np.abs(r - np.median(r)))) if r.size else 0.0


def output_hot_pixels(encoded_rgb: np.ndarray) -> int:
    """Bright dots of at most 9 px in a finished picture of a covered lens: linear max(R, G, B) far above its 3x3 median.
    The corners of a larger bright patch also stand out from their median, so a dot's size is that of the whole bright area it
    belongs to, measured above the local background."""
    m = colour.srgb_decode(encoded_rgb).max(axis=2)
    r = m - median3x3(m)
    limit = max(HOT_SIGMA * _residual_sigma(r), HOT_FLOOR)
    candidates = r > limit
    labels, n = label(candidates | (m - astro_metrics.background(m, BACKGROUND_CELL)[0] > limit))
    size = np.bincount(labels.ravel(), minlength=n + 1)
    found = np.unique(labels[candidates])
    return int((size[found] <= MAX_HOT_PIXELS).sum())


def raw_hot_pixels(dng_path: Path, cfa: str) -> int:
    """Hot pixels of one RAW frame of a covered lens, over its four colour planes."""
    if cfa not in cfa_tools.PATTERNS:
        raise ValueError(f"unknown CFA pattern {cfa!r}")
    return sum(stats.hot_pixel_count([plane], HOT_SIGMA) for plane in cfa_tools.split_planes(burst.read_dng(dng_path)))


@dataclass
class ThermalPhase:
    phase: int
    t_s: np.ndarray  # seconds since the phase's first row
    battery_c: np.ndarray
    status: np.ndarray
    headroom: np.ndarray
    other: dict = field(default_factory=dict)  # the remaining sources by column name


def read_thermal_csv(path: Path) -> list[ThermalPhase]:
    """The thermal log's phases in order. Empty cells become NaN."""
    with open(path, newline="") as f:
        reader = csv.DictReader(f)
        if reader.fieldnames != HEADER:
            raise ValueError(f"{Path(path).name}: unexpected header {reader.fieldnames}")
        rows = list(reader)

    def column(part, name):
        return np.array([float(r[name]) if r[name] else np.nan for r in part])

    out = []
    for phase in sorted({int(r["phase"]) for r in rows}):
        part = [r for r in rows if int(r["phase"]) == phase]
        t = column(part, "elapsed_s")
        out.append(ThermalPhase(phase, t - t[0], column(part, "battery"), column(part, "thermalStatus"), column(part, "thermalHeadroom"),
                                {k: column(part, k) for k in HEADER[5:]}))
    return out


def thermal_summary(p: ThermalPhase, minutes=(0, 5, 10, 15)) -> dict:
    """Battery temperature at the given minutes (None outside the readings), its rise over the value at 0, and the extremes."""
    known = np.isfinite(p.battery_c)
    t, c = p.t_s[known], p.battery_c[known]

    def at(minute):
        s = minute * 60
        return float(np.interp(s, t, c)) if len(t) and t[0] <= s <= t[-1] else None

    def extreme(a, pick):
        a = a[np.isfinite(a)]
        return float(pick(a)) if a.size else None

    status = extreme(p.status, np.max)
    return {"atMin": {m: at(m) for m in minutes}, "rise": float(c.max() - c[0]) if len(c) else None,
            "maxStatus": None if status is None else int(status), "minHeadroom": extreme(p.headroom, np.min), "durationS": float(p.t_s[-1])}

"""Patch metrics of the benchmark (M7 spec 7.2, 7.3, 7.5, 7.6): SNR, Delta E, brightness, dynamic range, clipping.

Patch indices are 0-based in code and 1-based (the chart's own numbers) in results. Wedge steps are counted from 0, as in the spec.
"""
import math
from pathlib import Path

import numpy as np

from . import bench_charts, burst, colour
from .bench_register import ChartFit, locate_wedge_sheets, map_mm
from .colorchecker import PatchStats, patch_stats

GREY = list(range(18, 24))      # patches 19 to 24
EXPOSURE_PATCHES = [19, 20, 21, 22]
WHITE_PATCHES = [19, 20, 21]
MIDDLE, BLACK = 21, 23          # patches 22 and 24
MIN_SLOPE, FLAT_TOP_SLOPE = 0.05, 0.1
MIN_SIGMA = 1e-9                # below this a patch has no noise at all
CLIPPED_PIXEL = 254 / 255
SHEET_TOLERANCE = 0.05


def _db(v: float) -> float:
    return 20 * math.log10(v)


def _slopes(y: list[float], reference) -> list[float]:
    """d ln Y / d ln Yref at each step from its neighbours, one-sided at the ends; 0 where a neighbour is not positive."""
    out = []
    for i in range(len(y)):
        a, b = max(i - 1, 0), min(i + 1, len(y) - 1)
        out.append(math.log(y[a] / y[b]) / math.log(reference[a] / reference[b]) if min(y[a], y[b]) > 0 else 0.0)
    return out


def grey_snr(patches: list[PatchStats], y_ref=None) -> list[dict]:
    """Per grey patch 19 to 24: plain SNR, and SNR_s = SNR x slope, which no tone curve changes. y_ref: the six reference luminances."""
    y_ref = colour.checker_reference_y()[GREY] if y_ref is None else np.asarray(y_ref)
    row = [patches[i] for i in GREY]
    out = []
    for p, g in zip(row, _slopes([p.y for p in row], y_ref)):
        r = {"patch": p.index + 1, "snrDb": _db(p.y / max(p.sigma_y, MIN_SIGMA)) if p.y > 0 else None, "slope": g, "clipped": p.clipped}
        if p.crushed_code or g < MIN_SLOPE or p.y <= 0:
            r["crushed"] = True
        else:
            r["snrSDb"] = r["snrDb"] + _db(g)
        out.append(r)
    return out


def _scale(y, reference) -> float:
    y, reference = np.asarray(y), np.asarray(reference)
    return float(reference @ y / (y @ y))


def exposure_scale(patches: list[PatchStats], y_ref=None) -> float:
    """The exposure factor that brings patches 20 to 23 closest to their reference luminance. y_ref: all 24 luminances."""
    y_ref = colour.checker_reference_y() if y_ref is None else np.asarray(y_ref)
    return _scale([patches[i].y for i in EXPOSURE_PATCHES], y_ref[EXPOSURE_PATCHES])


def _xyz_d50(rgb, space: str) -> np.ndarray:
    return colour.bradford_d65_to_d50(colour.linear_to_xyz(rgb, space))


def delta_e(patches: list[PatchStats], space: str, mode: str = "exposure", reference=None) -> dict:
    """CIEDE2000 of the 24 patches against `reference` (Lab D50). mode "exposure" scales the exposure first, "whitebalanced" also
    makes patches 20 to 22 as neutral as the reference's, "none" compares as rendered."""
    if mode not in ("exposure", "whitebalanced", "none"):
        raise ValueError(f"unknown mode {mode!r}")
    ref_lab = np.asarray(colour.CHECKER_LAB_D50 if reference is None else reference, dtype=np.float64)
    ref_xyz = colour.lab_to_xyz(ref_lab)
    rgb = np.array([p.rgb for p in patches], dtype=np.float64)
    if mode == "whitebalanced":
        white = colour.xyz_to_linear(colour.bradford_d50_to_d65(ref_xyz[WHITE_PATCHES]), space).mean(axis=0)
        rgb = rgb / np.maximum(rgb[WHITE_PATCHES].mean(axis=0), 1e-12) * white
    k = 1.0
    if mode != "none":
        y = rgb @ colour.RGB_TO_XYZ[space][1]
        k = _scale(y[EXPOSURE_PATCHES], ref_xyz[EXPOSURE_PATCHES, 1])
    lab = colour.xyz_to_lab(k * _xyz_d50(rgb, space))
    de = colour.ciede2000(ref_lab, lab)
    worst = int(de.argmax())
    return {"meanDe": float(de.mean()), "meanDc": float(colour.ciede2000_chroma(ref_lab, lab).mean()), "worstPatch": worst + 1,
            "worstDe": float(de[worst]), "perPatch": [float(v) for v in de], "exposureScale": k}


def brightness_black(patches: list[PatchStats], space: str, reference=None) -> dict:
    """B: L* of patch 22 as rendered, less its reference. K: L* of patch 24 after the exposure scale, less its reference."""
    ref_lab = np.asarray(colour.CHECKER_LAB_D50 if reference is None else reference, dtype=np.float64)
    k = exposure_scale(patches, colour.lab_to_xyz(ref_lab)[:, 1])
    light = colour.xyz_to_lab(_xyz_d50(patches[MIDDLE].rgb, space))[0]
    dark = colour.xyz_to_lab(k * _xyz_d50(patches[BLACK].rgb, space))[0]
    return {"B": float(light - ref_lab[MIDDLE, 0]), "K": float(dark - ref_lab[BLACK, 0])}


def _step_quads(fit: ChartFit) -> list[np.ndarray]:
    return [map_mm(fit, [(cx + i * w / 2, cy + j * h / 2) for i, j in ((-1, -1), (1, -1), (1, 1), (-1, 1))])
            for cx, cy, w, h in bench_charts.wedge_step_rois_mm()]


def _crop(quad: np.ndarray, shape) -> tuple[int, int, int, int]:
    x0, y0 = np.maximum(np.floor(quad.min(axis=0)).astype(int) - 1, 0)
    x1, y1 = np.minimum(np.ceil(quad.max(axis=0)).astype(int) + 2, [shape[1], shape[0]])
    if x1 <= x0 or y1 <= y0:
        raise ValueError("a wedge step lies outside the picture")
    return x0, y0, x1, y1


def wedge_reflectance(dng_path: Path, left: ChartFit | None = None, right: ChartFit | None = None) -> tuple[np.ndarray, list[str]]:
    """(reflectance of each step relative to step 0, warnings) from a merged linear DNG of both sheets under one lamp. left, right:
    the sheets' fits on the DNG's 2x2-averaged image; located there when not given."""
    raw = burst.read_dng(dng_path)
    h, w = raw.shape[0] // 2, raw.shape[1] // 2
    grey = raw[:2 * h, :2 * w].reshape(h, 2, w, 2).mean(axis=(1, 3))
    if left is None or right is None:
        found = locate_wedge_sheets(grey)
        if found is None:
            raise ValueError(f"{Path(dng_path).name}: wedge sheets not found")
        left, right = found
    sheets = []
    for fit in (left, right):
        means = []
        for i, quad in enumerate(_step_quads(fit)):
            x0, y0, x1, y1 = _crop(quad, grey.shape)
            part = grey[y0:y1, x0:x1]
            means.append(patch_stats(part[..., None], part, part[..., None], quad - [x0, y0], i).y)
        if min(means) <= 0:
            raise ValueError(f"{Path(dng_path).name}: a wedge step is black")
        sheets.append(np.array(means) / means[0])
    a, b = sheets
    r = (a + b) / 2
    warnings = [f"the two wedge sheets differ by {abs(a[i] - b[i]) / r[i]:.1%} at step {i}"
                for i in np.flatnonzero(np.abs(a - b) > SHEET_TOLERANCE * r)]
    return r, warnings


def wedge_patches(img, left: ChartFit, right: ChartFit) -> tuple[list[PatchStats], list[PatchStats]]:
    """The 21 steps of each sheet in a finished picture."""
    row = colour.RGB_TO_XYZ[img.space][1]
    out = []
    for fit in (left, right):
        steps = []
        for i, quad in enumerate(_step_quads(fit)):
            x0, y0, x1, y1 = _crop(quad, img.rgb.shape)
            encoded = img.rgb[y0:y1, x0:x1].astype(np.float64)
            linear = colour.srgb_decode(encoded)
            steps.append(patch_stats(linear, linear @ row, encoded, quad - [x0, y0], i))
        out.append(steps)
    return out[0], out[1]


def _wedge_steps(steps: list[PatchStats], r: np.ndarray, lux: float, bright: bool) -> list[dict]:
    slopes = _slopes([p.y for p in steps], r)
    out, flat_top = [], bright
    for p, g, reflectance in zip(steps, slopes, r):
        flat_top = flat_top and (p.clipped or g < FLAT_TOP_SLOPE)  # only the lightest steps of the bright sheet, without a gap
        # The code value alone does not decide here: a step at code 1 still counts while neighbouring steps differ and it has noise.
        crushed = p.y <= 0 or g < MIN_SLOPE or (p.crushed_code and p.sigma_y < MIN_SIGMA)
        out.append({"l": float(reflectance * lux), "clipped": p.clipped or flat_top,
                    "db": -math.inf if crushed else _db(p.y / max(p.sigma_y, MIN_SIGMA) * g)})
    return out


def _lowest(steps: list[dict], t: float) -> tuple[float | None, bool]:
    """(lowest luminance whose SNR_s is still t, whether every step reaches t). steps are sorted by luminance."""
    want = _db(t)
    good = [i for i, s in enumerate(steps) if s["db"] >= want]
    if not good:
        return None, False
    i = good[0]
    if i == 0:
        return steps[0]["l"], len(good) == len(steps)
    lo, hi = steps[i - 1], steps[i]
    if math.isinf(lo["db"]) or lo["l"] == hi["l"]:
        return hi["l"], False
    f = (want - lo["db"]) / (hi["db"] - lo["db"])
    return 2 ** (math.log2(lo["l"]) + f * (math.log2(hi["l"]) - math.log2(lo["l"]))), False


def dynamic_range(bright: list[PatchStats], dark: list[PatchStats], r: np.ndarray, lux_bright: float, lux_dark: float) -> dict:
    """Stops between the brightest unclipped step and the luminance where SNR_s falls to 1 (dr1) and 10 (dr10). A lower bound when
    every step is still above the limit. None when nothing qualifies."""
    steps = _wedge_steps(bright, r, lux_bright, True) + _wedge_steps(dark, r, lux_dark, False)
    clipped = sum(s["clipped"] for s in steps)
    usable = sorted((s for s in steps if not s["clipped"]), key=lambda s: s["l"])
    out = {"clippedSteps": clipped, "lHi": usable[-1]["l"] if usable else None}
    for t in (1, 10):
        low, bound = _lowest(usable, t) if usable else (None, False)
        out[f"lLo{t}"] = low
        out[f"dr{t}"] = math.log2(out["lHi"] / low) if low else None
        out[f"dr{t}LowerBound"] = bound
    return out


def clipped_fraction(encoded: np.ndarray, region: tuple[int, int, int, int]) -> float:
    """Share of the region's pixels with any channel at 254 of 255 or more."""
    x0, y0, x1, y1 = region
    return float((encoded[y0:y1, x0:x1].max(axis=2) >= CLIPPED_PIXEL - 1e-6).mean())


def low_percentile_y(y: np.ndarray, region, q: float = 0.5) -> float:
    x0, y0, x1, y1 = region
    return float(np.percentile(y[y0:y1, x0:x1], q))

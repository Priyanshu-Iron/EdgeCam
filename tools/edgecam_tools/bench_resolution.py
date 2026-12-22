"""Resolution and texture in object space (M7 spec 7.4, 7.7), on top of the slanted-edge and dead-leaves metrics of M5."""
import math

import numpy as np

from . import acutance as ac, chart, sfr
from .bench_register import ChartFit, map_mm, scale_along

KEEPER_RATIO = 0.8
CSF_END_CPD = 100.0  # the contrast sensitivity is below 1e-6 beyond this
MIN_EDGES = 4  # of 8; a median of fewer says little about the picture


def _edge_rois() -> list[tuple[str, tuple]]:
    rois = chart.chart_rois_mm()
    return [(f"{key}{i}", roi) for key in ("edgesV", "edgesH") for i, roi in enumerate(rois[key])]


def edge_normals_mm() -> list[tuple[float, float]]:
    """Unit normals of the chart's edges, in the order of the edge regions: 4 near-vertical edges, then 4 near-horizontal."""
    a = math.radians(chart.SQUARE_ANGLE_DEG)
    return [(math.cos(a), math.sin(a))] * 4 + [(-math.sin(a), math.cos(a))] * 4


def _crop(y: np.ndarray, fit: ChartFit, roi) -> np.ndarray:
    """The pixels inside the bounds of a region given in chart mm."""
    cx, cy, w, h = roi
    p = map_mm(fit, [(cx + i * w / 2, cy + j * h / 2) for i in (-1, 1) for j in (-1, 1)])
    (x0, y0), (x1, y1) = np.rint(p.min(axis=0) + 0.5).astype(int), np.rint(p.max(axis=0) + 0.5).astype(int)
    if x0 < 0 or y0 < 0 or x1 > y.shape[1] or y1 > y.shape[0]:
        raise ValueError("region outside the picture")
    return y[y0:y1, x0:x1]


def overshoot(esf: np.ndarray) -> float:
    """How far the edge rises above its bright side, as a fraction of the step. The two sides are the means of the outer 20%."""
    esf = np.asarray(esf, dtype=np.float64)
    n = max(1, len(esf) // 5)
    dark, bright = sorted((float(esf[:n].mean()), float(esf[-n:].mean())))
    return (float(esf.max()) - bright) / (bright - dark) if bright > dark else 0.0


def edge_results(y: np.ndarray, fit: ChartFit) -> list[dict]:
    """Per edge region: MTF50 in cycles per px and per chart mm, and overshoot; "error" says why an edge has none."""
    out = []
    for (name, roi), normal in zip(_edge_rois(), edge_normals_mm()):
        row = {"roi": name, "mtf50Px": None, "mtf50Mm": None, "overshoot": None, "error": None}
        try:
            r = sfr.edge_mtf(_crop(y, fit, roi))
            row["overshoot"] = overshoot(r["esf"])
            row["mtf50Px"] = sfr.mtf50(r["freq"], r["mtf"])
            if row["mtf50Px"] is None:
                row["error"] = "MTF stays above 0.5 up to 1 cycle per pixel"
            else:
                row["mtf50Mm"] = row["mtf50Px"] * scale_along(fit, normal)
        except ValueError as e:
            row["error"] = str(e)
        out.append(row)
    return out


def _noise_like(flat: np.ndarray, side: int) -> np.ndarray:
    """A side x side noise field with the radial power spectrum of `flat`. The chart's flat patches are smaller than its texture,
    while texture_mtf subtracts two spectra with the same bins. The seed is fixed, so results repeat."""
    f, psd = ac.radial_psd(flat)
    grid = np.hypot(np.fft.fftfreq(side)[:, None], np.fft.rfftfreq(side)[None, :])
    white = np.fft.rfft2(np.random.default_rng(0).normal(size=(side, side)))
    return np.fft.irfft2(white * np.sqrt(np.interp(grid, f, psd)), s=(side, side))


def _square(a: np.ndarray) -> np.ndarray:
    n = min(a.shape)
    y0, x0 = (a.shape[0] - n) // 2, (a.shape[1] - n) // 2
    return a[y0:y0 + n, x0:x0 + n]


def acutance_common(y: np.ndarray, fit: ChartFit, rho_ref: float) -> float:
    """Texture acutance with the chart shown at the same physical size for every camera: rho_ref is the common scale in px per mm.

    Two things are tied to the chart instead of to each camera's pixels, else the same picture scores differently at another pixel
    count. The target's level is fitted over one band in cycles per mm (texture_mtf's `scale` turns its 0.04 cycles per px limit
    into 0.04 rho_ref cycles per mm). And the sum over the eye's sensitivity always covers its full range: detail finer than a
    camera's pixels can hold counts as absent, not as unasked."""
    rois = chart.chart_rois_mm()
    patch = _square(_crop(y, fit, rois["deadLeaves"]))
    # The quieter of the two flat patches: shading or a reflection on one of them would count as noise.
    flat = min((_square(_crop(y, fit, r)) for r in rois["flat"]), key=lambda a: a.std())
    side = patch.shape[0]
    freq, mtf = ac.texture_mtf(patch, _noise_like(flat, side), chart.chart_beta(), scale=fit.px_per_mm / rho_ref)
    ppd = ac.PPD_100 * fit.px_per_mm / rho_ref
    beyond = np.arange(len(freq) + 1, math.ceil(CSF_END_CPD / ppd * side) + 1) / side
    return ac.acutance(np.concatenate([freq, beyond]), np.concatenate([mtf, np.zeros(len(beyond))]), ppd)


def chart_resolution(y: np.ndarray, fit: ChartFit, rho_ref: float | None) -> dict:
    """The picture's medians over the 8 edges; acutance only when rho_ref is given, None too when the texture cannot be measured."""
    edges = edge_results(y, fit)
    good = [e for e in edges if e["error"] is None]
    enough = len(good) >= MIN_EDGES
    texture = None
    if rho_ref is not None:
        try:
            texture = acutance_common(y, fit, rho_ref)
        except ValueError:
            pass
    return {"mtf50Mm": float(np.median([e["mtf50Mm"] for e in good])) if enough else None,
            "lwph": float(np.median([e["mtf50Px"] for e in good]) * 2 * y.shape[0]) if enough else None,
            "overshootMax": max(e["overshoot"] for e in good) if good else None, "acutance": texture, "pxPerMm": fit.px_per_mm, "edges": edges}


def keeper(mtf50_mm: float | None, tripod_median_mm: float, ratio: float = KEEPER_RATIO) -> tuple[bool, str]:
    """(kept, reason): a handheld shot counts when it is at least `ratio` as sharp as the same app's tripod shots."""
    if mtf50_mm is None:
        return False, "chart not found"
    r = mtf50_mm / tripod_median_mm
    return (True, "") if r >= ratio else (False, f"MTF50 {r:.2f} of tripod")

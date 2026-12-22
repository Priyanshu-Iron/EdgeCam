"""Synthetic handheld bursts for the super-resolution evaluation (M5 spec 10.1).

A grey scene is rendered on a canvas `factor` times finer than the raw grid, then sampled per frame at shifts of whole
canvas pixels, so the true image and every shift are exact. Layout positions are raw px measured from the frame's top
left corner, with pixel i covering [i, i + 1); rectangles are (x0, y0, x1, y1).
"""
import dataclasses
import functools
import json
import math
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from . import chart, synth_burst, synth_calibration as sc
from .acutance import fit_beta, render_dead_leaves
from .resample import bilinear
from .sfr import srgb_to_linear

GAINS = {"R": 0.8, "G": 1.0, "B": 0.6}
CFA = "GBRG"
ISO = 1600
WAVES, WAVE_RADIUS, WAVE_AMPLITUDE = 40, 0.12, 0.08
LEAF_VALUES = np.linspace(0.1, 0.7, 601)


@dataclass
class SrLayout:
    width: int
    height: int
    square_centre: tuple
    square_side: float
    square_angle_deg: float
    grating_rect: tuple
    grating_f: float
    dead_leaves_rect: tuple
    flat_rect: tuple
    beta: float

    def to_json(self) -> dict:
        return dataclasses.asdict(self)

    @staticmethod
    def from_json(doc: dict) -> "SrLayout":
        return SrLayout(**{k: tuple(v) if isinstance(v, list) else v for k, v in doc.items()})


def default_shifts(frames: int = 8, seed: int = 11) -> list[tuple[float, float]]:
    """(0, 0), then multiples of 1/8 px uniform in [0, 2) per axis."""
    k = np.random.default_rng(seed).integers(0, 16, (frames, 2)) / 8.0
    k[0] = 0
    return [(float(x), float(y)) for x, y in k]


def _blur(canvas: np.ndarray, sigma: float) -> np.ndarray:
    fy = np.fft.fftfreq(canvas.shape[0])[:, None]
    fx = np.fft.rfftfreq(canvas.shape[1])[None, :]
    g = np.exp(-2 * np.pi**2 * sigma**2 * fy**2) * np.exp(-2 * np.pi**2 * sigma**2 * fx**2)
    return np.fft.irfft2(np.fft.rfft2(canvas) * g, s=canvas.shape)


@functools.lru_cache(maxsize=1)
def _canvas(width, height, factor, optical_sigma, margin, seed) -> tuple[np.ndarray, SrLayout]:
    layout = SrLayout(width, height, (128.0, 128.0), 120.0, 5.0, (288, 64, 416, 160), 0.6, (40, 200, 200, 360), (300, 260, 364, 324), 0.0)
    x = (np.arange((width + 2 * margin) * factor) + 0.5) / factor - margin
    y = (np.arange((height + 2 * margin) * factor) + 0.5) / factor - margin

    def where(rect):
        x0, y0, x1, y1 = (round((v + margin) * factor) for v in rect)
        return slice(y0, y1), slice(x0, x1)

    rng = np.random.default_rng(seed)
    radius = WAVE_RADIUS * np.sqrt(rng.random(WAVES))
    angle, phase = 2 * np.pi * rng.random((2, WAVES))
    fx, fy = radius * np.cos(angle), radius * np.sin(angle)
    waves = (np.exp(1j * (2 * np.pi * np.outer(y, fy) + phase)) @ np.exp(2j * np.pi * np.outer(fx, x))).real
    waves *= WAVE_AMPLITUDE / math.sqrt(WAVES)
    canvas = 0.4 + waves

    cx, cy = layout.square_centre
    r = where((cx - 80, cy - 80, cx + 80, cy + 80))
    c, s = math.cos(math.radians(layout.square_angle_deg)), math.sin(math.radians(layout.square_angle_deg))
    dx, dy = x[r[1]] - cx, (y[r[0]] - cy)[:, None]
    inside = np.maximum(np.abs(dx * c + dy * s), np.abs(dy * c - dx * s)) <= layout.square_side / 2
    canvas[r] = np.where(inside, 0.12, 0.55)

    r = where(layout.grating_rect)
    canvas[r] = 0.4 + 0.25 * np.sin(2 * np.pi * layout.grating_f * x[r[1]]) + waves[r] / 4

    side = layout.dead_leaves_rect[2] - layout.dead_leaves_rect[0]
    leaves = render_dead_leaves(side * factor, 0.5 * factor, 40.0 * factor, values=LEAF_VALUES, seed=5)
    canvas[where(layout.dead_leaves_rect)] = leaves
    layout.beta = fit_beta(leaves)
    canvas[where(layout.flat_rect)] = 0.4
    canvas = _blur(canvas, optical_sigma * factor)
    canvas.flags.writeable = False
    return canvas, layout


def render_canvas(width: int = 512, height: int = 384, factor: int = 8, optical_sigma: float = 0.3, margin: int = 4,
                  seed: int = 7) -> tuple[np.ndarray, SrLayout]:
    """(read-only canvas of linear values, layout): `margin` extra raw px on every side."""
    canvas, layout = _canvas(width, height, factor, optical_sigma, margin, seed)
    return canvas, dataclasses.replace(layout)


def render_chart_canvas(width: int = 512, height: int = 384, factor: int = 8, optical_sigma: float = 0.3, margin: int = 4,
                        chart_fraction: float = 0.8, background: float = 0.25) -> tuple[np.ndarray, np.ndarray]:
    """The printed chart, centred and filling `chart_fraction` of the frame, on a uniform background. Also returns the 2x3
    affine from chart mm to raw px with pixel centres at integers (the convention of chart.find_fiducials)."""
    s = chart_fraction * min(width / chart.CHART_MM[0], height / chart.CHART_MM[1])
    tx, ty = (width - s * chart.CHART_MM[0]) / 2, (height - s * chart.CHART_MM[1]) / 2
    x = (np.arange((width + 2 * margin) * factor) + 0.5) / factor - margin
    y = (np.arange((height + 2 * margin) * factor) + 0.5) / factor - margin
    px = 300 / 25.4
    col, row = np.meshgrid((x - tx) / s * px - 0.5, (y - ty) / s * px - 0.5)
    canvas = bilinear(srgb_to_linear(chart.render_chart(300)), col, row, background)
    return _blur(canvas, optical_sigma * factor), np.array([[s, 0.0, tx - 0.5], [0.0, s, ty - 0.5]])


def frames_from_canvas(canvas: np.ndarray, shifts, width: int, height: int, factor: int, margin: int, a: float, b: float,
                       seed: int, noise: bool = True) -> list[np.ndarray]:
    """uint16 GBRG mosaics with frame(x) = scene(x - s), black 64 and white 1023, noise variance a * signal + b (DN above black)."""
    gain = np.empty((height, width))
    for p, colour in enumerate(CFA):
        gain[p // 2::2, p % 2::2] = GAINS[colour]
    out = []
    for n, (sx, sy) in enumerate(shifts):
        x0, y0 = (margin - sx) * factor, (margin - sy) * factor
        if x0 != round(x0) or y0 != round(y0):
            raise ValueError(f"shift ({sx}, {sy}) is not a multiple of 1/{factor} px")
        x0, y0 = round(x0), round(y0)
        if min(x0, y0) < 0 or y0 + height * factor > canvas.shape[0] or x0 + width * factor > canvas.shape[1]:
            raise ValueError(f"shift ({sx}, {sy}) leaves the canvas margin of {margin} px")
        window = canvas[y0:y0 + height * factor, x0:x0 + width * factor]
        signal = window.reshape(height, factor, width, factor).mean(axis=(1, 3)) * gain * (sc.WHITE - sc.BLACK)
        if noise:
            sigma = np.sqrt(np.maximum(a * signal + b, 0.0))
            signal = signal + np.random.default_rng(seed + n).normal(size=signal.shape) * sigma
        out.append(np.clip(np.rint(sc.BLACK + signal), 0, sc.WHITE).astype(np.uint16))
    return out


def write_sr_burst(folder: Path, frames: int = 8, shifts=None, a: float = 0.1, b: float = 1.0, seed: int = 11,
                   zero_shift: bool = False) -> SrLayout:
    """Burst folder with DNGs, burst.json, layout.json and a matching calibration in calibration/0/."""
    folder = Path(folder)
    if zero_shift:
        shifts = [(0.0, 0.0)] * frames
    elif shifts is None:
        shifts = default_shifts(frames, seed)
    canvas, layout = render_canvas()
    mosaics = frames_from_canvas(canvas, shifts, layout.width, layout.height, 8, 4, a, b, seed)
    synth_burst.write_frames(folder, mosaics, CFA, iso=ISO, a=a, b=b, neutral=(0.8, 1.0, 0.6))
    synth_burst.write_matching_calibration(folder / "calibration" / "0", layout.width, layout.height, a, b, iso=ISO)
    (folder / "layout.json").write_text(json.dumps(layout.to_json(), indent=2) + "\n")
    return layout

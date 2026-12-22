"""Synthetic benchmark sessions for the tests: the chart wall as three made-up apps would save it. Never a source of results.

The scene is drawn at 300 dpi and averaged over whole blocks, so the scales are 300 / 25.4 / 3 = 3.94 and 300 / 25.4 / 4 = 2.95 px per
mm. The ColorChecker is drawn smaller than the real one, which keeps the pictures small.
"""
import functools
import json
from pathlib import Path

import numpy as np
from PIL import Image

from . import chart, colour, shot_list
from .colorchecker import render_checker

DPI = 300
PX_PER_MM = DPI / 25.4
WALL = 0.35           # linear luminance of the wall
CHECKER_PITCH_MM = 20.0
START_MS = 1_700_000_000_000
# blur is the sigma on the chart in mm, noise the sigma of linear values before the tone curve y ** gamma, colour a gain per channel.
DEFAULTS = {
    "edgecam": {"blurMm": 0.25, "noise": 0.003, "gamma": 1.0, "colour": (1.0, 1.0, 1.0), "block": 3, "marginMm": 12, "orientation": 1},
    "stock": {"blurMm": 0.25, "noise": 0.003, "gamma": 1.0, "colour": (1.04, 1.0, 0.96), "block": 4, "marginMm": 16, "orientation": 6},
    "gcam": {"blurMm": 0.25, "noise": 0.003, "gamma": 1.0, "colour": (0.97, 1.0, 1.03), "block": 3, "marginMm": 14, "orientation": 1},
}
NIGHT = {"edgecam": {"gamma": 0.9}, "stock": {"gamma": 1.2}, "gcam": {"gamma": 1.0}}


def _blur(a: np.ndarray, sigma: float) -> np.ndarray:
    fy, fx = np.fft.fftfreq(a.shape[0])[:, None], np.fft.rfftfreq(a.shape[1])[None, :]
    return np.fft.irfft2(np.fft.rfft2(a) * np.exp(-2 * (np.pi * sigma) ** 2 * (fy**2 + fx**2)), s=a.shape)


@functools.lru_cache(maxsize=8)
def _wall(blur_mm: float, block: int, margin_mm: int) -> np.ndarray:
    """Linear RGB of the chart with the ColorChecker to its right."""
    m = round(margin_mm * PX_PER_MM)
    sheet = colour.srgb_decode(chart.render_chart(DPI) / 255.0)
    grey = _blur(np.pad(sheet, m, constant_values=WALL), blur_mm * PX_PER_MM)
    h, w = grey.shape[0] // block, grey.shape[1] // block
    grey = grey[:h * block, :w * block].reshape(h, block, w, block).mean(axis=(1, 3))
    checker = colour.srgb_decode(render_checker(CHECKER_PITCH_MM * PX_PER_MM / block, background=float(colour.srgb_encode(WALL)))[0])
    out = np.full((h, w + checker.shape[1], 3), WALL)
    out[:, :w] = grey[..., None]
    out[m // block:m // block + checker.shape[0], w:] = checker
    return out


def _photo(look: dict, rng) -> Image.Image:
    scene = _wall(look["blurMm"], look["block"], look["marginMm"]) * look["colour"]
    seen = np.clip(scene + rng.normal(0, look["noise"], scene.shape[:2])[..., None], 0, 1) ** look["gamma"]
    code = np.rint(np.asarray(colour.srgb_encode(seen)) * 255).astype(np.uint8)
    if look["orientation"] == 6:  # stored turned counterclockwise; a viewer turns it back
        code = np.rot90(code, 1)
    return Image.fromarray(np.ascontiguousarray(code))


def write_synthetic_session(root: Path, differences: dict) -> list[Path]:
    """A B1-like session with setups C100-1x and C5-night, 3 shots per app. differences: {setup: {app: {key of DEFAULTS: value}}}."""
    folder = Path(root) / "B1"
    rng = np.random.default_rng(11)
    setups = [s for s in shot_list.load()[1] if s.id in ("C100-1x", "C5-night")]
    images, marks, t = [], [], START_MS
    for setup in setups:
        t += 1000
        marks.append({"setup": setup.id, "atMs": t, "lux": setup.lux[0], "luxDark": None, "phase": "before"})
        for app in shot_list.APPS:
            look = {**DEFAULTS[app], **(NIGHT[app] if setup.id == "C5-night" else {}), **differences.get(setup.id, {}).get(app, {})}
            for n in range(1, setup.shots[app] + 1):
                t += 1000
                name = f"images/{app}/{setup.id}_{n}.jpg"
                (folder / name).parent.mkdir(parents=True, exist_ok=True)
                exif = Image.Exif()
                exif[0x0112] = look["orientation"]
                exif[0x0110] = "synthetic"
                _photo(look, rng).save(folder / name, quality=100, subsampling=0, exif=exif)
                images.append({"_id": len(images) + 1, "datetaken": t, "setup": setup.id, "app": app, "n": n, "kind": "photo", "file": name})
    (folder / "session.json").write_text(json.dumps({
        "schemaVersion": 1, "session": "B1", "startMs": START_MS, "fingerprint": "SYNTHETIC", "packages": {a: f"synthetic.{a}" for a in shot_list.APPS},
        "versions": {a: "synthetic" for a in shot_list.APPS}, "marks": marks, "images": images}, indent=2) + "\n")
    return [folder]

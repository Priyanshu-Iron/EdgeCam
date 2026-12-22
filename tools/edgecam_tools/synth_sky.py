"""Synthetic star fields with exact truth (M6 spec 10): stars on a rotating sky, a still foreground, hot pixels, a satellite.

Positions are raw px with pixel centres at integers. A ray r in the reference camera frame is at R_n r in frame n, with
R_n = rotation(pole, n * rate); frame 0 is the reference.
"""
import dataclasses
import json
import math
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from . import synth_burst

MIN_SEPARATION_PX = 12.0
STAR_REACH_SIGMA = 5.0
LINE_HALF_WIDTH = 1.0  # the satellite trail: full brightness on the line, falling to 0 at this distance + 0.5 px
FOREGROUND_LEVEL, FOREGROUND_CONTRAST, FOREGROUND_SMOOTH_PX = 0.6, 0.25, 3.0
ISO = 6400


@dataclass
class SkySpec:
    width: int
    height: int
    fx: float
    frames: int
    frame_interval_s: float
    pole: tuple[float, float, float]
    rate_rad_per_frame: float
    stars: int
    flux_min: float
    flux_max: float
    fwhm_raw: float
    sky_dn: float
    a: float
    b: float
    k1: float = 0.0
    horizon: tuple[float, float, float] | None = None  # (h0, A, L): foreground where y > h0 + A sin(2 pi x / L)
    lights: int = 0
    hot: list[tuple[int, int, float]] = ()
    satellite: tuple[int, float] | None = None  # (frame, dn)
    seed: int = 1
    cfa: str = "GBRG"
    black: float = 64.0
    white: int = 1023


def rotation(axis, angle: float) -> np.ndarray:
    """Right-handed rotation by `angle` about `axis` (Rodrigues)."""
    x, y, z = np.asarray(axis, dtype=np.float64) / np.linalg.norm(axis)
    k = np.array([[0, -z, y], [z, 0, -x], [-y, x, 0]])
    return np.eye(3) + math.sin(angle) * k + (1 - math.cos(angle)) * (k @ k)


def project(rays: np.ndarray, fx: float, cx: float, cy: float, k1: float = 0.0) -> np.ndarray:
    """N x 2 raw positions of N x 3 rays; radial distortion xd = xu (1 + k1 |xu|^2)."""
    rays = np.asarray(rays, dtype=np.float64)
    u = rays[:, :2] / rays[:, 2:3]
    return u * (1 + k1 * (u * u).sum(axis=1, keepdims=True)) * fx + [cx, cy]


def _unproject(xy: np.ndarray, fx: float, cx: float, cy: float, k1: float) -> np.ndarray:
    d = (np.asarray(xy, dtype=np.float64) - [cx, cy]) / fx
    r = np.hypot(d[:, 0], d[:, 1])
    u = r.copy()
    for _ in range(20):  # Newton on u (1 + k1 u^2) = r
        u -= (u * (1 + k1 * u * u) - r) / (1 + 3 * k1 * u * u)
    d *= np.where(r > 0, u / np.maximum(r, 1e-300), 1.0)[:, None]
    rays = np.column_stack([d, np.ones(len(d))])
    return rays / np.linalg.norm(rays, axis=1, keepdims=True)


def render_stars(shape, xy, flux, fwhm: float, supersample: int = 5) -> np.ndarray:
    """Circular Gaussians of total `flux`, integrated over each pixel by supersample x supersample points."""
    h, w = shape
    img = np.zeros((h, w))
    sigma = fwhm / 2.3548
    reach = math.ceil(STAR_REACH_SIGMA * sigma) + 1
    off = (np.arange(supersample) + 0.5) / supersample - 0.5
    norm = 1.0 / (math.sqrt(2 * math.pi) * sigma)

    def profile(lo, hi, centre):
        d = np.arange(lo, hi)[:, None] + off[None, :] - centre
        return (norm * np.exp(-d * d / (2 * sigma * sigma))).mean(axis=1)

    for (x, y), f in zip(np.asarray(xy, dtype=np.float64), np.asarray(flux, dtype=np.float64)):
        x0, x1 = max(0, math.floor(x) - reach), min(w, math.floor(x) + reach + 2)
        y0, y1 = max(0, math.floor(y) - reach), min(h, math.floor(y) + reach + 2)
        if x0 < x1 and y0 < y1:
            img[y0:y1, x0:x1] += f * np.outer(profile(y0, y1, y), profile(x0, x1, x))
    return img


def _place_stars(spec: SkySpec, rng) -> np.ndarray:
    placed = np.empty((0, 2))
    for _ in range(1000 * max(spec.stars, 1)):
        if len(placed) == spec.stars:
            return placed
        p = rng.random(2) * [spec.width, spec.height] - 0.5
        if len(placed) == 0 or np.hypot(*(placed - p).T).min() >= MIN_SEPARATION_PX:
            placed = np.vstack([placed, p])
    if len(placed) == spec.stars:
        return placed
    raise ValueError(f"cannot place {spec.stars} stars {MIN_SEPARATION_PX:g} px apart in {spec.width}x{spec.height}")


def _foreground(spec: SkySpec, rng) -> tuple[np.ndarray, np.ndarray, list]:
    """(mask, signal, light positions): smoothed noise around a level below the sky's, plus point lights."""
    y, x = np.mgrid[0:spec.height, 0:spec.width].astype(np.float64)
    h0, amplitude, length = spec.horizon
    mask = y > h0 + amplitude * np.sin(2 * np.pi * x / length)
    f = np.hypot(np.fft.fftfreq(spec.height)[:, None], np.fft.rfftfreq(spec.width)[None, :])
    texture = np.fft.irfft2(np.fft.rfft2(rng.normal(size=mask.shape)) * np.exp(-2 * (np.pi * FOREGROUND_SMOOTH_PX * f) ** 2), s=mask.shape)
    signal = spec.sky_dn * np.maximum(FOREGROUND_LEVEL + FOREGROUND_CONTRAST * texture / texture.std(), 0)
    rows, cols = np.nonzero(mask)
    pick = rng.permutation(rows.size)[:spec.lights]
    lights = [(int(cols[i]), int(rows[i])) for i in pick]
    if lights:
        signal = signal + render_stars(mask.shape, np.array(lights), np.full(len(lights), spec.flux_max), spec.fwhm_raw)
    return mask, signal, lights


def make_sky(spec: SkySpec) -> tuple[list[np.ndarray], dict]:
    """uint16 Bayer frames (the sky is grey, so every channel sees the same signal) and the truth. Noise variance is
    a * signal + b, signal in DN above black. truth["foreground"] is a bool mask; the rest is plain lists."""
    scene_rng, noise_rng = (np.random.default_rng([spec.seed, k]) for k in (0, 1))
    shape = (spec.height, spec.width)
    cx, cy = (spec.width - 1) / 2, (spec.height - 1) / 2
    rays = _unproject(_place_stars(spec, scene_rng), spec.fx, cx, cy, spec.k1)
    flux = np.exp(scene_rng.uniform(math.log(spec.flux_min), math.log(spec.flux_max), spec.stars))
    mask, ground, lights = np.zeros(shape, bool), None, []
    if spec.horizon is not None:
        mask, ground, lights = _foreground(spec, scene_rng)
    line = ((0.0, 0.15 * spec.height), (spec.width - 1.0, 0.45 * spec.height))
    frames, positions, rotations = [], [], []
    for n in range(spec.frames):
        r = rotation(spec.pole, spec.rate_rad_per_frame * n)
        xy = project(rays @ r.T, spec.fx, cx, cy, spec.k1)
        signal = spec.sky_dn + render_stars(shape, xy, flux, spec.fwhm_raw)
        if spec.satellite is not None and spec.satellite[0] == n:
            (x0, y0), (x1, y1) = line
            y, x = np.indices(shape)
            distance = np.abs((x1 - x0) * (y - y0) - (y1 - y0) * (x - x0)) / math.hypot(x1 - x0, y1 - y0)
            signal += spec.satellite[1] * np.clip(LINE_HALF_WIDTH + 0.5 - distance, 0, 1)
        if ground is not None:
            signal = np.where(mask, ground, signal)
        for x, y, excess in spec.hot:
            signal[y, x] += excess
        noise = noise_rng.normal(size=shape) * np.sqrt(np.maximum(spec.a * signal + spec.b, 0))
        frames.append(np.clip(np.rint(spec.black + signal + noise), 0, spec.white).astype(np.uint16))
        positions.append(xy.tolist())
        rotations.append(r.tolist())
    truth = {"intrinsics": [spec.fx, spec.fx, cx, cy], "k1": spec.k1, "rays": rays.tolist(), "flux": flux.tolist(), "positions": positions,
             "rotations": rotations, "pole": list(spec.pole), "rateRadPerFrame": spec.rate_rad_per_frame, "foreground": mask,
             "lights": lights, "hot": [list(p) for p in spec.hot],
             "satellite": None if spec.satellite is None else {"frame": spec.satellite[0], "dn": spec.satellite[1], "line": line}}
    return frames, truth


def write_sky_burst(spec: SkySpec, folder: Path) -> dict:
    """Sum DNGs (one frame each), burst.json, astro.json and truth.json; the foreground mask goes to foreground.npy."""
    folder = Path(folder)
    frames, truth = make_sky(spec)
    interval = round(spec.frame_interval_s * 1e9)
    black = int(spec.black) if float(spec.black).is_integer() else spec.black
    synth_burst.write_frames(folder, frames, spec.cfa, black, spec.white, ISO, interval, spec.a, spec.b, frame_interval_ns=interval)
    doc = json.loads((folder / "burst.json").read_text())
    doc["requested"]["extraTags"] = {"mode": "astro", "coadd": "1"}
    doc["temperatures"], doc["gyro"] = [], []
    for entry in doc["frames"]:
        entry["coaddCount"] = 1
    (folder / "burst.json").write_text(json.dumps(doc))
    sub_frames = [{"index": i, "file": e["file"], "firstTimestampNs": e["sensorTimestampNs"], "lastTimestampNs": e["sensorTimestampNs"],
                   "frames": 1, "rho": None, "rhoUsed": 0, "heat": "RUN", "moved": False, "gyroPxPerS": None}
                  for i, e in enumerate(doc["frames"])]
    (folder / "astro.json").write_text(json.dumps(
        {"schemaVersion": 1, "intrinsics": truth["intrinsics"], "intrinsicsSource": "synthetic", "focusDioptres": 0.0, "subFrames": sub_frames,
         "heatEvents": [], "pausedNs": 0, "throttledNs": 0, "stoppedEarly": None, "mosaic": None}))
    np.save(folder / "foreground.npy", truth["foreground"])
    saved = {k: v for k, v in truth.items() if k != "foreground"}
    (folder / "truth.json").write_text(json.dumps({**saved, "spec": dataclasses.asdict(spec)}))
    return truth

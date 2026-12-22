"""Star, sky noise, hot pixel and temperature metrics for astro images (M6 spec 9). NumPy only, no code shared with pipeline/.

Background mesh after Bertin and Arnouts 1996; matched-filter detection; circular Gaussian fits by Levenberg-Marquardt.
Images are linear and single channel unless named rgb. Positions have pixel centres at integers.
"""
import math

import numpy as np

from . import sfr

FWHM_PER_SIGMA = 2.3548
BORDER_PX = 8
CLIP_SIGMA, CLIP_PASSES = 3.0, 5
CROWDED = 0.3
FIT_ITERATIONS, FIT_TOLERANCE, MAX_CENTRE_MOVE = 30, 1e-8, 2.0
MIN_SIGMA = 0.2  # a single bright pixel has no width; the fit stops here and reports FWHM 0.47
STAR_FWHM = (1.0, 12.0)
SATURATION_FRACTION = 0.95
FWHM_MIN_SNR = 20.0
SKY_CLEAR_FWHM = 3.0
HOT_SIGMA, HOT_NEIGHBOUR = 8.0, 0.25
FINISHED_MAX_FWHM, FINISHED_MIN_RATIO = 2.0, 2.5
SLOPE_WINDOW_S = 600.0


def grey_from_bayer(raw: np.ndarray, black: float) -> np.ndarray:
    """Mean of each 2x2 quad above black, half the size."""
    raw = np.asarray(raw, dtype=np.float64)
    h, w = raw.shape[0] // 2, raw.shape[1] // 2
    return raw[:2 * h, :2 * w].reshape(h, 2, w, 2).mean(axis=(1, 3)) - black


def luminance_from_srgb8(rgb: np.ndarray) -> np.ndarray:
    return sfr.luminance(sfr.srgb_to_linear(rgb))


def _clipped(values: np.ndarray) -> tuple[float, float]:
    """(mode, standard deviation) after iterative clipping about the median."""
    v = values.ravel()
    for _ in range(CLIP_PASSES):
        median, std = np.median(v), v.std()
        keep = np.abs(v - median) <= CLIP_SIGMA * std
        if keep.all():
            break
        v = v[keep]
    median, mean, std = float(np.median(v)), float(v.mean()), float(v.std())
    if std > 0 and abs(mean - median) / std < CROWDED:
        return 2.5 * median - 1.5 * mean, std
    return median, std


def _median3(mesh: np.ndarray) -> np.ndarray:
    p = np.pad(mesh, 1, mode="edge")
    h, w = mesh.shape
    return np.median([p[i:i + h, j:j + w] for i in range(3) for j in range(3)], axis=0)


def _spread(mesh: np.ndarray, ys: np.ndarray, xs: np.ndarray, shape) -> np.ndarray:
    """Bilinear between cell centres (ys, xs), constant beyond the outer ones."""
    rows = np.array([np.interp(np.arange(shape[1]), xs, r) for r in mesh])
    i = np.clip(np.searchsorted(ys, np.arange(shape[0])) - 1, 0, max(len(ys) - 2, 0))
    if len(ys) == 1:
        return np.repeat(rows, shape[0], axis=0)
    t = np.clip((np.arange(shape[0]) - ys[i]) / (ys[i + 1] - ys[i]), 0, 1)[:, None]
    return rows[i] * (1 - t) + rows[i + 1] * t


def background(img: np.ndarray, cell: int = 32) -> tuple[np.ndarray, np.ndarray]:
    """Background and noise maps from a mesh of about cell x cell px."""
    img = np.asarray(img, dtype=np.float64)
    edges = [np.linspace(0, n, max(1, round(n / cell)) + 1).astype(int) for n in img.shape]
    stats = np.array([[_clipped(img[a:b, c:d]) for c, d in zip(edges[1], edges[1][1:])] for a, b in zip(edges[0], edges[0][1:])])
    ys, xs = ((e[:-1] + e[1:] - 1) / 2 for e in edges)
    return tuple(_spread(_median3(stats[..., k]), ys, xs, img.shape) for k in (0, 1))


def _separable(img: np.ndarray, k: np.ndarray) -> np.ndarray:
    r = len(k) // 2
    p = np.pad(img, r, mode="reflect")
    rows = sum(c * p[i:i + img.shape[0]] for i, c in enumerate(k))
    return sum(c * rows[:, i:i + img.shape[1]] for i, c in enumerate(k))


def detect(img, bg, noise, fwhm_guess: float = 2.0, threshold: float = 5.0) -> list[tuple[int, int, float]]:
    """(x, y, significance) of matched-filter peaks, in raster order; of equal neighbours the first in raster order wins."""
    sigma = fwhm_guess / FWHM_PER_SIGMA
    r = math.ceil(3 * sigma)
    k = np.exp(-np.arange(-r, r + 1) ** 2 / (2 * sigma * sigma))
    k /= k.sum()
    noise = np.maximum(noise, 1e-6 * max(1.0, float(np.abs(bg).max())))  # a noise-free image must not divide by zero
    s = _separable(np.asarray(img, dtype=np.float64) - bg, k) / (noise * (k * k).sum())
    if min(s.shape) <= 2 * BORDER_PX:
        return []
    b = BORDER_PX
    core = s[b:-b, b:-b]
    peak = core >= threshold
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            if (dy, dx) != (0, 0):
                other = s[b + dy:s.shape[0] - b + dy, b + dx:s.shape[1] - b + dx]
                peak &= core >= other if (dy, dx) > (0, 0) else core > other
    ys, xs = np.nonzero(peak)
    return [(int(x) + b, int(y) + b, float(core[y, x])) for y, x in zip(ys, xs)]


def fit_gaussian(img, x: int, y: int, half: int = 5) -> dict | None:
    """Least-squares A exp(-r^2 / 2 sigma^2) + C on the (2 half + 1)^2 window; None if it fails or wanders off."""
    x0, y0 = max(0, x - half), max(0, y - half)
    win = np.asarray(img)[y0:y + half + 1, x0:x + half + 1].astype(np.float64)
    yy, xx = np.indices(win.shape)
    yy, xx, v = yy.ravel() + y0, xx.ravel() + x0, win.ravel()
    c = float(np.median(v))
    amp = float(np.asarray(img)[y, x]) - c
    if amp <= 0:
        return None
    p = np.array([amp, x, y, 1.0, c], dtype=np.float64)

    def model(q):
        dx, dy = xx - q[1], yy - q[2]
        g = np.exp(-(dx * dx + dy * dy) / (2 * q[3] ** 2))
        return q[0] * g + q[4], g, dx, dy

    def residual(q):
        with np.errstate(all="ignore"):
            f, g, dx, dy = model(q)
        return v - f, g, dx, dy

    r, g, dx, dy = residual(p)
    cost, damping, converged = float(r @ r), 1e-3, False
    for _ in range(FIT_ITERATIONS):
        s = p[3]
        ag = p[0] * g
        j = np.column_stack([g, ag * dx / s**2, ag * dy / s**2, ag * (dx * dx + dy * dy) / s**3, np.ones_like(g)])
        a, b = j.T @ j, j.T @ r
        try:
            step = np.linalg.solve(a + damping * np.diag(np.maximum(np.diag(a), 1e-12)), b)
        except np.linalg.LinAlgError:
            return None
        q = p + step
        q[3] = max(q[3], MIN_SIGMA)
        trial = residual(q)
        new_cost = float(trial[0] @ trial[0])
        if new_cost <= cost:
            done = cost - new_cost <= FIT_TOLERANCE * cost
            p, cost, damping = q, new_cost, damping * 0.2
            r, g, dx, dy = trial
            if done:
                converged = True
                break
        else:
            damping *= 8
            if damping > 1e12:  # no downhill step left: already at the minimum
                converged = True
                break
    if not converged or p[3] <= 0 or p[0] <= 0 or math.hypot(p[1] - x, p[2] - y) > MAX_CENTRE_MOVE:
        return None
    return {"A": float(p[0]), "x0": float(p[1]), "y0": float(p[2]), "sigma": float(p[3]), "C": float(p[4]), "fwhm": float(FWHM_PER_SIGMA * p[3])}


def _near_peaks(shape, peaks, radius: float) -> np.ndarray:
    near = np.zeros(shape, bool)
    r = math.ceil(radius)
    yy, xx = np.mgrid[-r:r + 1, -r:r + 1]
    disc = yy * yy + xx * xx <= radius * radius
    for x, y, _ in peaks:
        y0, y1, x0, x1 = max(0, y - r), min(shape[0], y + r + 1), max(0, x - r), min(shape[1], x + r + 1)
        near[y0:y1, x0:x1] |= disc[y0 - y + r:y1 - y + r, x0 - x + r:x1 - x + r]
    return near


def measure(img, saturation: float | None = None, mask=None, plate_scale: float | None = None) -> dict:
    """Stars, FWHM and sky noise. mask is True on the foreground; plate_scale is arcseconds per px. sky_level is the median background."""
    img = np.asarray(img, dtype=np.float64)
    bg, noise = background(img)
    peaks = detect(img, bg, noise)
    stars = []
    for x, y, significance in peaks:
        if mask is not None and mask[y, x]:
            continue
        if saturation is not None and img[y - 1:y + 2, x - 1:x + 2].max() >= SATURATION_FRACTION * saturation:
            continue
        fit = fit_gaussian(img, x, y)
        if fit is not None and STAR_FWHM[0] <= fit["fwhm"] <= STAR_FWHM[1]:
            stars.append({"x": fit["x0"], "y": fit["y0"], "fwhm": fit["fwhm"], "amplitude": fit["A"],
                          "snr": fit["A"] / max(float(noise[y, x]), 1e-300), "significance": significance})
    sharp = [s["fwhm"] for s in stars if s["snr"] >= FWHM_MIN_SNR]
    fwhm = float(np.median(sharp)) if sharp else None
    sky = ~_near_peaks(img.shape, peaks, SKY_CLEAR_FWHM * (fwhm or 2.0))
    if mask is not None:
        sky &= ~np.asarray(mask, bool)
    sky_noise = sky_level = None
    if sky.any():
        d = (img - bg)[sky]
        sky_noise = float(1.4826 * np.median(np.abs(d - np.median(d))))
        sky_level = float(np.median(bg[sky]))
    return {"star_count": len(stars), "median_fwhm_px": fwhm,
            "median_fwhm_arcsec": fwhm * plate_scale if fwhm is not None and plate_scale is not None else None,
            "sky_noise": sky_noise, "sky_noise_rel": sky_noise / sky_level if sky_level is not None and sky_level > 0 else None,
            "sky_level": sky_level, "stars": stars}


def hot_pixels_raw(raw: np.ndarray, black: float, cfa: str) -> list[tuple[int, int]]:
    """Raw (x, y) of isolated bright pixels: more than 8 sigma above the median of the 8 same-colour neighbours, with every
    neighbour less than a quarter of that above the plane's background (a star's halo is above it, so stars do not count).
    black and cfa do not change the answer (every position is compared with itself); they are checked so a wrong input is noticed."""
    if len(cfa) != 4 or not math.isfinite(black):
        raise ValueError(f"bad CFA {cfa!r} or black level {black!r}")
    raw = np.asarray(raw, dtype=np.float64)
    out = []
    for p in range(4):
        plane = raw[p // 2::2, p % 2::2]
        h, w = plane.shape
        level, noise = background(plane)
        q = np.pad(plane, 1, mode="reflect")
        around = np.stack([q[i:i + h, j:j + w] for i in range(3) for j in range(3) if (i, j) != (1, 1)])
        # Only pixels above most of their neighbours can qualify, so the medians are taken there alone.
        ys, xs = np.nonzero(plane - around.min(axis=0) > HOT_SIGMA * noise)
        n = around[:, ys, xs]
        median = np.median(n, axis=0)
        excess = plane[ys, xs] - median
        hot = (excess > HOT_SIGMA * noise[ys, xs]) & (n.max(axis=0) - level[ys, xs] < HOT_NEIGHBOUR * excess)
        out += [(int(2 * x + p % 2), int(2 * y + p // 2)) for x, y in zip(xs[hot], ys[hot])]
    return sorted(out, key=lambda t: (t[1], t[0]))


def hot_pixels_finished(rgb_linear: np.ndarray, bg_y: np.ndarray, noise_y: np.ndarray) -> list[tuple[int, int]]:
    """(x, y) of small coloured dots in a finished image: sharp luminance peaks far stronger in one channel than in another."""
    rgb = np.asarray(rgb_linear, dtype=np.float64)
    y_img = sfr.luminance(rgb)
    peaks = detect(y_img, bg_y, noise_y, threshold=HOT_SIGMA)
    if not peaks:
        return []
    channel_bg = [background(rgb[..., c])[0] for c in range(3)]
    out = []
    for x, y, _ in peaks:
        excess = [float(rgb[y, x, c] - channel_bg[c][y, x]) for c in range(3)]
        if max(excess) < FINISHED_MIN_RATIO * max(min(excess), 0.0):
            continue
        fit = fit_gaussian(y_img, x, y)
        if fit is not None and fit["fwhm"] <= FINISHED_MAX_FWHM:
            out.append((x, y))
    return out


def temperature_timeline(astro_json: dict, burst_json: dict) -> dict:
    """series: {source: [[seconds, value]]}, states: [[seconds, state]] (from RUN at 0), rho per sub-frame in order, and per
    source the maximum and the least-squares slope over the first 10 minutes. Seconds count from the first logged instant."""
    temps = burst_json.get("temperatures") or []
    subs = sorted(astro_json.get("subFrames") or [], key=lambda s: s["index"])
    events = sorted(astro_json.get("heatEvents") or [], key=lambda e: e["atNs"])
    stamps = [t["timestampNs"] for t in temps] + [e["atNs"] for e in events] + [s[k] for s in subs for k in ("firstTimestampNs", "lastTimestampNs")]
    if not stamps:
        return {"series": {}, "states": [], "secondsPerState": {}, "rho": [], "summary": {}}
    t0, end = min(stamps), (max(stamps) - min(stamps)) / 1e9
    series = {}
    for t in sorted(temps, key=lambda t: t["timestampNs"]):
        series.setdefault(t["source"], []).append([(t["timestampNs"] - t0) / 1e9, float(t["value"])])
    states = [[0.0, events[0]["from"] if events else "RUN"]] + [[(e["atNs"] - t0) / 1e9, e["to"]] for e in events]
    seconds = {}
    for (start, state), stop in zip(states, [s[0] for s in states[1:]] + [end]):
        seconds[state] = seconds.get(state, 0.0) + stop - start
    summary = {}
    for source, points in series.items():
        early = np.array([p for p in points if p[0] <= SLOPE_WINDOW_S])
        slope = None
        if len(early) >= 2 and np.ptp(early[:, 0]) > 0:
            x = early[:, 0] - early[:, 0].mean()
            slope = float(x @ (early[:, 1] - early[:, 1].mean()) / (x @ x) * 60)
        summary[source] = {"max": max(p[1] for p in points), "slopePerMin": slope}
    rho = [{"index": s["index"], "t": (s["firstTimestampNs"] - t0) / 1e9, "rho": s.get("rho")} for s in subs]
    return {"series": series, "states": states, "secondsPerState": seconds, "rho": rho, "summary": summary}


def plot_timeline(timeline: dict, path) -> None:
    """One panel per source plus the dark-current ratio, with the heat states shaded."""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    panels = [(k, v) for k, v in timeline["series"].items()]
    rho = [[r["t"], r["rho"]] for r in timeline["rho"] if r["rho"] is not None]
    if rho:
        panels.append(("dark current ratio", rho))
    fig, axes = plt.subplots(max(len(panels), 1), 1, sharex=True, figsize=(8, 2.2 * max(len(panels), 1)), squeeze=False)
    end = sum(timeline["secondsPerState"].values())
    colours = {"THROTTLE": "#f2c14e", "PAUSE": "#e07a3f", "STOP": "#b3261e"}
    for ax, (name, points) in zip(axes[:, 0], panels):
        ax.plot(*np.array(points).T, marker=".", color="#1f4e79")
        ax.set_ylabel(name)
        states = timeline["states"]
        for (start, state), stop in zip(states, [s[0] for s in states[1:]] + [end]):
            if state in colours:
                ax.axvspan(start, stop, color=colours[state], alpha=0.3, lw=0)
    axes[-1, 0].set_xlabel("seconds since the press (shaded: throttle, pause, stop)")
    fig.tight_layout()
    fig.savefig(path, dpi=120)
    plt.close(fig)

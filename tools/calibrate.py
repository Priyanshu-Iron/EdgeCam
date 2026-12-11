"""calibrate.py: fit a calibration store from calibration runs or from the M0 probe bursts (spec section 7.1).

    calibrate.py --runs <run folder> [<run folder> ...] --out <store root>
    calibrate.py --from-m0 <device_profile.json> --bursts <bursts root> --out <store root>

Frames are read one set at a time, planes are processed in row bands, and the hot pixel map is built in two passes
over the sets (candidates, then excess at the candidates), so peak memory stays near a few frames' worth.
"""
import argparse
import datetime
import json
import os
import sys
from dataclasses import dataclass
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst, calib_store, cfa as cfa_mod, hotpixels, noise_fit, overrides, shading, stats  # noqa: E402

TOOL_VERSION = "1"
BLOCK = 32
FLAT_FRACTION = 0.40
DARK_EXPOSURE_NS = 10_000_000
MIN_FRAMES_HOT = 3


@dataclass
class SetRef:
    kind: str  # "dark", "ladder", "darkHq", "flat"
    iso: int
    exposure_ns: int
    folder: Path
    hot_pixel_mode: int
    status: str  # "ok", "partial", "outOfRange"
    target_fraction: float | None


# ---------------------------------------------------------------- set discovery

def sets_from_runs(run_dirs):
    camera_id, first, sets = None, None, []
    for run_dir in map(Path, run_dirs):
        manifest = json.loads((run_dir / "calibration_run.json").read_text())
        if camera_id is None:
            camera_id, first = str(manifest["cameraId"]), manifest
        elif str(manifest["cameraId"]) != camera_id:
            raise ValueError(f"{run_dir} is for camera {manifest['cameraId']}, not {camera_id}")
        for step in manifest.get("steps", {}).values():
            for s in (step.get("evidence") or {}).get("sets", []):
                if s.get("status") == "failed" or not s.get("folder"):
                    continue
                sets.append(SetRef(s["kind"], int(s["iso"]), int(s["exposureNs"]), run_dir / "bursts" / s["folder"],
                                   int(s.get("hotPixelMode", 0)), s["status"], s.get("targetFraction")))
    if camera_id is None:
        raise ValueError("no runs given")
    return camera_id, sets, first


def _first_entry(folder):
    manifest = burst.load_manifest(folder)
    entries = [e for e in manifest["frames"] if e.get("file") and (Path(folder) / e["file"]).is_file()]
    return manifest, entries


def _centre_fraction(folder, entry):
    frame = burst.read_dng(Path(folder) / entry["file"])
    h, w = frame.shape
    x, y = burst.centre_origin(w, h, 128)
    black = cfa_mod.frame_black(entry)
    white = entry.get("dynamicWhiteLevel") or entry["whiteLevel"]
    planes = burst.planes(frame, x, y, 128, 128)
    level = np.mean([stats.mean(p) - black[i] for i, p in enumerate(planes)])
    return level / (white - black.mean())


def sets_from_m0(profile, bursts_root, camera_id="0"):
    bursts_root = Path(bursts_root)
    evidence = profile["cameras"][camera_id]["tests"]["rawIsClean"]["evidence"]
    out = []
    for kind, names in (("dark", evidence["darkBursts"]), ("flat", evidence["flatBursts"])):
        for name in names:
            folder = bursts_root / name
            manifest, entries = _first_entry(folder)
            if not entries:
                continue
            first = entries[0]
            hpm = int(manifest.get("requested", {}).get("hotPixelMode", 0))
            if kind == "dark":
                out.append(SetRef("dark", first["iso"], first["exposureTimeNs"], folder, hpm, "ok", None))
            else:
                ok = 0.24 <= _centre_fraction(folder, first) <= 0.56
                out.append(SetRef("flat", first["iso"], first["exposureTimeNs"], folder, hpm,
                                  "ok" if ok else "outOfRange", FLAT_FRACTION))
    known = {s.folder.name for s in out}
    for folder in sorted(p for p in bursts_root.iterdir() if p.is_dir() and p.name not in known):
        try:
            manifest, entries = _first_entry(folder)
        except (OSError, ValueError):
            continue
        if not entries or str(manifest.get("cameraId")) != camera_id:
            continue
        first = entries[0]
        if first["iso"] == 1600 and first["exposureTimeNs"] > 1_000_000_000:
            out.append(SetRef("ladder", 1600, first["exposureTimeNs"], folder, int(manifest.get("requested", {}).get("hotPixelMode", 0)),
                              "partial" if len(entries) < 6 else "ok", None))
    return out


# ---------------------------------------------------------------- loading

@dataclass
class Loaded:
    frames: np.ndarray  # (n, H, W) uint16
    blacks: np.ndarray  # (n, 4) CFA position order
    white: float
    entries: list
    manifest: dict


def load_set(ref):
    manifest, entries = _first_entry(ref.folder)
    if not entries:
        return None
    first = burst.read_dng(ref.folder / entries[0]["file"])
    frames = np.empty((len(entries),) + first.shape, dtype=np.uint16)
    frames[0] = first
    for i, e in enumerate(entries[1:], 1):
        frames[i] = burst.read_dng(ref.folder / e["file"])
    blacks = np.stack([cfa_mod.frame_black(e) for e in entries])
    white = float(entries[0].get("dynamicWhiteLevel") or entries[0]["whiteLevel"])
    return Loaded(frames, blacks, white, entries, manifest)


def _plane(frames, p):
    return frames[:, p // 2::2, p % 2::2]


def _dark_set(ref, data):
    return hotpixels.DarkSet(ref.iso, ref.exposure_ns, data.frames, data.blacks)


# ---------------------------------------------------------------- fits

def _iso_bins(sets):
    """Binned (signal, variance) points per CFA position over the sets of one ISO. Returns (per-plane bins, black0, white)
    or (None, None, None) when no set has 2 or more frames."""
    per_plane = [([], []) for _ in range(4)]
    black0 = None
    white = None
    for ref in sets:
        data = load_set(ref)
        if data is None or len(data.entries) < 2:
            continue
        white = data.white
        black0 = data.blacks[0] if black0 is None else black0
        for p in range(4):
            s, v = noise_fit.block_stats(_plane(data.frames, p), data.blacks[:, p], data.white, BLOCK)
            per_plane[p][0].append(s)
            per_plane[p][1].append(v)
        del data
    if black0 is None:
        return None, None, None
    bins = [noise_fit.bin_points(np.concatenate(per_plane[p][0]), np.concatenate(per_plane[p][1]), white - black0[p])
            for p in range(4)]
    return bins, black0, white


def binned_points(sets):
    """{iso: [(signal array, variance array) per CFA position]} for the report's plots (dark and flat sets only)."""
    out = {}
    for iso in sorted({s.iso for s in sets if s.kind in ("dark", "flat")}):
        bins, _, _ = _iso_bins([s for s in sets if s.iso == iso and s.kind in ("dark", "flat")])
        if bins is not None:
            out[iso] = [(np.array([b.signal for b in noise_fit.usable_bins(pb)]),
                         np.array([b.variance for b in noise_fit.usable_bins(pb)])) for pb in bins]
    return out


def _fit_iso(iso, sets):
    """sets: SetRefs with 2+ frames at this ISO (dark and flat). Returns (entry fields, None) or (None, reason)."""
    all_bins, black0, white = _iso_bins(sets)
    if all_bins is None:
        return None, "no set with 2 or more frames"
    a, b, rms, points, ranges = [], [], [], [], []
    for p in range(4):
        bins = all_bins[p]
        used = noise_fit.usable_bins(bins)
        rng_ = noise_fit.signal_range(bins)
        fit = noise_fit.fit_linear(bins)
        if fit is None or rng_ is None:
            return None, f"only {len(used)} usable noise bins in CFA position {p} (need 3)"
        a.append(fit[0]); b.append(fit[1]); rms.append(fit[2]); points.append(len(used)); ranges.append(rng_)
    return {"a": a, "b": b, "points": min(points), "fitRmsRelative": max(rms),
            "signalRangeDn": [min(r[0] for r in ranges), max(r[1] for r in ranges)]}, None


def _noise_source(iso, darks, flats):
    f = [r for r in flats if abs((r.target_fraction or 0) - FLAT_FRACTION) < 1e-6]
    if f:
        return f[0]
    if darks:
        return darks[0]
    return flats[0] if flats else None


def _shape_and_factor(ref):
    data = load_set(ref)
    if data is None or len(data.entries) < 2:
        return None
    # One plane at a time (the FFT tiles of all four planes together would need over 1 GB at full size). Every plane
    # has the same tile count, so the pooled shape weights each plane by its sigma^2 and the pooled factor by its variance.
    shapes, sigma2s, factors, variances = [], [], [], []
    for p in range(4):
        plane = noise_fit.central_region(_plane(data.frames, p)).astype(np.float64)
        plane -= plane.mean(axis=(1, 2), keepdims=True)
        noise = noise_fit.temporal_noise(plane)
        del plane
        shape, sigma2 = noise_fit.noise_shape(noise, crop=False)
        shapes.append(shape); sigma2s.append(sigma2)
        factors.append(noise_fit.correlation_factor(noise)); variances.append(float(noise.var()))
        del noise
    w = np.array(sigma2s)
    pooled = (np.array(shapes) * w[:, None]).sum(axis=0) / w.sum()
    v = np.array(variances)
    return [float(x) for x in pooled], float((np.array(factors) * v).sum() / v.sum())


def _hal_ratio(ref):
    data = load_set(ref)
    if data is None or len(data.entries) < 2:
        return None
    profile = data.entries[0].get("noiseProfile") or []
    if len(profile) < 8:
        return None
    h, w = data.frames.shape[1:]
    size = min(512, (min(h, w) // 2) & ~1)
    x, y = burst.centre_origin(w, h, size)
    ratios = []
    for p in range(4):
        planes_by_frame = [burst.planes(f, x, y, size, size)[p] for f in data.frames]
        signal = np.mean([stats.mean(q) for q in planes_by_frame]) - data.blacks[:, p].mean()
        predicted = stats.predicted_variance_dn(profile[2 * p], profile[2 * p + 1], signal, data.white - data.blacks[:, p].mean())
        if predicted <= 0:
            return None
        ratios.append(stats.temporal_variance_detrended(planes_by_frame) / predicted)
    return float(np.mean(ratios))


def _dark_current(iso, refs, skipped):
    seen, rows = set(), []
    for ref in refs:
        if ref.exposure_ns in seen:
            continue
        data = load_set(ref)
        if data is None or len(data.entries) < 2:
            continue
        seen.add(ref.exposure_ns)
        var, mean = zip(*[noise_fit.dark_stats(_plane(data.frames, p), data.blacks[:, p]) for p in range(4)])
        rows.append((ref.exposure_ns, list(var), list(mean)))
    if len(rows) < 2:
        skipped.append({"item": f"darkCurrent ISO {iso}", "reason": "fewer than 2 dark exposures"})
        return None
    rows.sort(key=lambda r: r[0])
    return {"iso": iso, "exposuresNs": [r[0] for r in rows], "varianceDn2": [r[1] for r in rows], "meanOffsetDn": [r[2] for r in rows]}


def _hot_pixels(sets, skipped):
    ladder = [s for s in sets if s.kind == "ladder"]
    if not ladder:
        skipped.append({"item": "hotPixels", "reason": "no dark ladder"})
        return None, {"status": "skipped", "reason": "no dark ladder"}
    use = [s for s in sets if s.kind in ("dark", "ladder")]
    mask, kept = None, []
    for ref in use:  # pass 1: candidates
        data = load_set(ref)
        if data is None or len(data.entries) < MIN_FRAMES_HOT:
            continue
        m = hotpixels.candidate_mask(_dark_set(ref, data))
        mask = m if mask is None else (mask | m)
        kept.append(ref)
        del data
    if mask is None:
        skipped.append({"item": "hotPixels", "reason": "no dark set with 3 or more frames"})
        return None, {"status": "skipped", "reason": "no dark set with 3 or more frames"}
    ys, xs = np.nonzero(mask)
    excess = np.zeros((len(ys), len(kept)), dtype=np.float64)
    for i, ref in enumerate(kept):  # pass 2: excess at the candidates
        data = load_set(ref)
        excess[:, i] = hotpixels.excess_at(_dark_set(ref, data), ys, xs)
        del data
    records = hotpixels.fit_records(ys, xs, excess, [r.iso for r in kept], [r.exposure_ns for r in kept])
    used_ladder = [r for r in kept if r.kind == "ladder"]
    return records, {"status": "measured", "reason": None, "isos": sorted({r.iso for r in used_ladder}) or sorted({r.iso for r in kept}),
                     "maxExposureNs": max(r.exposure_ns for r in kept)}


def _hal_verdict(sets, skipped):
    hq = [s for s in sets if s.kind == "darkHq"]
    out = {"verdict": "inconclusive", "reason": "no high-quality-mode frames", "offCount": 0, "onCount": 0}
    if not hq:
        skipped.append({"item": "halHotPixelCorrection", "reason": out["reason"]})
        return out
    for h in hq:
        match = [s for s in sets if s.kind == "ladder" and s.iso == h.iso and s.exposure_ns == h.exposure_ns]
        if not match:
            continue
        off_data, on_data = load_set(match[0]), load_set(h)
        if off_data is None or on_data is None:
            continue
        off = hotpixels.hot_count(_dark_set(match[0], off_data))
        on = hotpixels.hot_count(_dark_set(h, on_data))
        dark = float(np.mean([noise_fit.dark_stats(_plane(off_data.frames, p), off_data.blacks[:, p])[1] for p in range(4)]))
        verdict, reason = hotpixels.hal_hot_pixel_verdict(off, on, dark)
        out = {"verdict": verdict, "reason": reason, "offCount": off, "onCount": on, "iso": h.iso, "exposureNs": h.exposure_ns,
               "darkSignalDn": dark}
        break
    else:
        out["reason"] = "no ladder set at the high-quality set's ISO and exposure"
    if out["verdict"] == "inconclusive":
        skipped.append({"item": "halHotPixelCorrection", "reason": out["reason"]})
    return out


def _shading(sets, cfa, skipped):
    empty = {"status": "skipped", "reason": None, "rawShadingApplied": None, "rawCornerToCentre": None,
             "halMapCornerToCentre": None, "iso": None}
    flats = sorted((s for s in sets if s.kind == "flat" and s.target_fraction is not None
                    and abs(s.target_fraction - FLAT_FRACTION) < 1e-6 and s.status == "ok"), key=lambda s: s.iso)
    if not flats:
        empty["reason"] = "no flat field at 40%"
        skipped.append({"item": "shading", "reason": empty["reason"]})
        return empty, None
    ref = flats[0]
    data = load_set(ref)
    doc = dict(empty, iso=ref.iso)

    def fail(reason):
        doc.update(status="inconclusive", reason=reason)
        skipped.append({"item": "shading", "reason": reason})
        return doc, None
    try:
        grid = shading.flat_grid(data.frames, data.blacks)
    except ValueError as e:
        return fail(str(e))
    raw = shading.corner_to_centre(grid)
    hal = None
    first = data.entries[0]
    if first.get("shadingFile") and (ref.folder / first["shadingFile"]).is_file():
        try:
            hal = shading.corner_to_centre(cfa_mod.read_hal_shading(ref.folder / first["shadingFile"], cfa))
        except ValueError:
            hal = None
    applied, reason = shading.decide(raw, hal)
    if reason == "degenerate flat field":
        return fail(reason)
    gains, note = shading.gain_map_checked(grid)
    doc.update(rawShadingApplied=applied, rawCornerToCentre=[float(x) for x in raw],
               halMapCornerToCentre=None if hal is None else [float(x) for x in hal])
    if gains is None:
        return fail(note)
    doc.update(status="measured", reason=reason or note)
    if reason:
        skipped.append({"item": "shading", "reason": reason})
    if note:
        skipped.append({"item": "shading gain map", "reason": note})
    return doc, gains


def build_calibration(sets, camera_id, source, run_ids, shading_map_size=(17, 13)):
    """Returns (document, hot pixel records or None, shading gains or None). Never raises for missing or degenerate data."""
    skipped = []
    first_ref = next((s for s in sets if (s.folder / "burst.json").is_file()), None)
    if first_ref is None:
        raise ValueError("no usable sets")
    manifest, entries = _first_entry(first_ref.folder)
    e0 = entries[0]
    doc = {
        "schemaVersion": calib_store.SCHEMA_VERSION, "cameraId": camera_id,
        "createdAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "toolVersion": TOOL_VERSION, "source": source, "runIds": list(run_ids),
        "device": {"model": manifest["model"], "buildFingerprint": manifest["buildFingerprint"]},
        "sensor": {"width": manifest["width"], "height": manifest["height"], "cfa": manifest["cfa"],
                   "whiteLevel": int(e0["whiteLevel"]), "blackLevel": [float(v) for v in e0["blackLevel"]]},
        "channelOrder": "cfaPosition", "noise": {"model": "variance = a * signal + b", "isos": [], "darkCurrent": []},
    }
    cfa = manifest["cfa"]
    isos = sorted({s.iso for s in sets if s.kind in ("dark", "flat")})
    for iso in isos:
        darks = [s for s in sets if s.kind == "dark" and s.iso == iso]
        flats = [s for s in sets if s.kind == "flat" and s.iso == iso]
        fit, why = _fit_iso(iso, darks + flats)
        if fit is None:
            skipped.append({"item": f"noise ISO {iso}", "reason": why})
            continue
        src = _noise_source(iso, darks, flats)
        sf = _shape_and_factor(src)
        if sf is None:
            skipped.append({"item": f"noise ISO {iso}", "reason": "no set with 2 or more frames for the noise shape"})
            continue
        f40 = [f for f in flats if abs((f.target_fraction or 0) - FLAT_FRACTION) < 1e-6]
        hal = _hal_ratio(f40[0]) if f40 else None
        exposure = (darks[0] if darks else flats[0]).exposure_ns
        doc["noise"]["isos"].append({
            "iso": iso, "exposureNs": exposure, "a": fit["a"], "b": fit["b"], "signalRangeDn": fit["signalRangeDn"],
            "points": fit["points"], "fitRmsRelative": fit["fitRmsRelative"], "fitQuality": noise_fit.fit_quality(fit["fitRmsRelative"]),
            "spatialCorrelationFactor": sf[1], "noiseShape": sf[0], "halRatio": hal})
    ladder_isos = sorted({s.iso for s in sets if s.kind == "ladder"})
    for iso in ladder_isos:
        refs = [s for s in sets if s.iso == iso and s.kind in ("dark", "ladder")]
        refs.sort(key=lambda s: (s.exposure_ns, s.kind != "dark"))
        dc = _dark_current(iso, refs, skipped)
        if dc:
            doc["noise"]["darkCurrent"].append(dc)
    records, hp = _hot_pixels(sets, skipped)
    doc["hotPixels"] = {"status": hp["status"], "reason": hp["reason"], "file": None, "count": 0, "detectionSigma": 8.0,
                        "isos": hp.get("isos", []), "maxExposureNs": hp.get("maxExposureNs", 0)}
    sh, gains = _shading(sets, cfa, skipped)
    sh.update(file=None, gridWidth=0, gridHeight=0)
    doc["shading"] = sh
    doc["halHotPixelCorrection"] = _hal_verdict(sets, skipped)
    doc["colour"] = {"status": "skipped", "reason": "no ColorChecker available"}
    skipped.append({"item": "colour", "reason": "no ColorChecker available"})
    doc["skipped"] = skipped
    return doc, records, gains


# ---------------------------------------------------------------- CLI

def _default_overrides():
    root = Path(os.environ.get("EDGECAM_DATA") or Path.home() / "EdgeCamData")
    return root / "profile" / "profile_overrides.json"


def main(argv=None):
    ap = argparse.ArgumentParser(prog="calibrate.py")
    ap.add_argument("--runs", nargs="+", type=Path)
    ap.add_argument("--from-m0", type=Path, dest="from_m0")
    ap.add_argument("--bursts", type=Path)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--overrides", type=Path, default=None, help="profile_overrides.json to update (default $EDGECAM_DATA/profile/profile_overrides.json)")
    args = ap.parse_args(argv)
    if bool(args.runs) == bool(args.from_m0):
        ap.error("give either --runs or --from-m0")
    if args.from_m0 and not args.bursts:
        ap.error("--from-m0 needs --bursts")
    if args.runs:
        camera_id, sets, _ = sets_from_runs(args.runs)
        source, run_ids = "calibration-run", [Path(r).name for r in args.runs]
    else:
        profile = json.loads(args.from_m0.read_text())
        camera_id = "0"
        sets = sets_from_m0(profile, args.bursts, camera_id)
        source, run_ids = "m0-probe-bursts", sorted({s.folder.name for s in sets})
    if not sets:
        print("no usable sets", file=sys.stderr)
        return 1
    doc, records, gains = build_calibration(sets, camera_id, source, run_ids)
    for s in doc["skipped"]:
        print(f"skipped {s['item']}: {s['reason']}")
    if not doc["noise"]["isos"]:
        print("no ISO could be fitted", file=sys.stderr)
        return 1
    camera_dir = args.out / camera_id
    calib_store.write_store(camera_dir, doc, records, gains)
    problems = calib_store.validate(camera_dir)
    if problems:
        for p in problems:
            print(f"invalid store: {p}", file=sys.stderr)
        return 1
    for e in doc["noise"]["isos"]:
        print(f"ISO {e['iso']}: a={np.round(e['a'], 4).tolist()} b={np.round(e['b'], 3).tolist()} "
              f"points={e['points']} rms={e['fitRmsRelative']:.3f} {e['fitQuality']} halRatio={e['halRatio']}")
    sh, hp, hal = doc["shading"], doc["hotPixels"], doc["halHotPixelCorrection"]
    print(f"shading: {sh['status']} rawShadingApplied={sh['rawShadingApplied']} {sh['reason'] or ''}")
    print(f"hot pixels: {hp['status']} count={hp['count']} {hp['reason'] or ''}")
    print(f"halHotPixelCorrection: {hal['verdict']} (off {hal['offCount']}, on {hal['onCount']})")
    if hal["verdict"] != "inconclusive":
        path = args.overrides or _default_overrides()
        path.parent.mkdir(parents=True, exist_ok=True)
        evidence = {k: hal[k] for k in ("offCount", "onCount", "iso", "exposureNs", "darkSignalDn") if k in hal}
        overrides.write_overrides(path, doc["device"]["buildFingerprint"], camera_id,
                                  {"halHotPixelCorrection": {"verdict": hal["verdict"], "reason": hal["reason"], "evidence": evidence}})
        print(f"wrote halHotPixelCorrection override to {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

"""The three-way analysis of benchmark sessions (M7 spec 7, 11, 12): from session folders to bench.json.

Every picture gives a flat {metric: value} record; group_cells turns records into one cell per metric, condition and app. Whatever
could not be measured is listed with its reason and never enters a comparison.
"""
import datetime
import hashlib
import json
import math
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

from . import (bench_astro, bench_compare as bc, bench_image, bench_patches as bp, bench_resolution as br, burst, chart, colorchecker, colour,
               m3_timing, shot_list)
from .bench_compare import APPS, Cell
from .bench_register import SimilarFit, common_region, fit_similar, locate_chart, locate_wedge_sheets, map_mm
from .shot_list import Setup

try:
    from . import tuned_params
except ImportError:  # added by M7 Task 11
    tuned_params = None

MODULE_MISSING = "tuned params module missing"
MAX_RESIDUAL_PX = 2.0
ACUTANCE_SETUPS = ("C100-1x", "C100-2x")
KEEPER_REFERENCE, OWN_DAY, NIGHT_SETUPS = "C5-night", "C100-1x", ("C5-night", "C1-night")
HEADLINE_PATCH = 22
THERMAL_PHASES = {1: "edgecam", 2: "stock", 3: "gcam"}
THERMAL_MINUTES, MAX_START_DIFFERENCE_C = 15, 2.0
MIN_SHOTS = 2          # of cells that are a median over shots
MAX_LUX_DRIFT = 0.10
PREVIEW_SIDE = 1600
# What each kind of analysis named in the shot list measures; the compared metrics are those with a rule.
METRICS = {
    "chart": ["mtf50Mm", "acutance"], "checker": ["snrS", "meanDe", "brightnessAbs", "blackAbs"], "wedge": ["dr1", "clippedSteps"],
    "clipping": ["clippedFraction"], "stars": ["starCount", "fwhm", "skyNoise"], "hotPixels": ["hotAfter"],
}
INFORMATION = {
    "chart": ["lwph", "overshootMax", "lowY"],
    "checker": ["snr", *(f"snrS{p}" for p in range(19, 25) if p != HEADLINE_PATCH), "meanDeWhiteBalanced", "meanDeAsRendered", "meanDc", "B", "K"],
    "wedge": ["dr10"], "stars": ["skyLevel"],
}


@dataclass
class View:
    """The part of a picture that every app's picture of the setup shows, in px of the picture after turning it by 180 degrees if `turned`."""
    region: tuple[int, int, int, int]
    scale: float  # picture px per reference px
    turned: bool


def parse_points(text: str) -> tuple[str, list[tuple[float, float]]]:
    """IMAGE=x1,y1,x2,y2,... -> (IMAGE, points)"""
    name, _, values = text.rpartition("=")
    try:
        v = [float(x) for x in values.split(",")]
    except ValueError:
        v = []
    if not name or len(v) not in (8, 16):
        raise ValueError(f"expected IMAGE=x1,y1,... with 4 points (8 for two wedge sheets), not {text!r}")
    return name, list(zip(v[::2], v[1::2]))


def _names(path: Path, key: str) -> bool:
    return path.name == key or path.as_posix().endswith("/" + key)


def _override(overrides: dict, kind: str, path: Path):
    return next((points for key, points in overrides.get(kind, {}).items() if _names(path, key)), None)


def _check_overrides(overrides: dict, paths: list[Path]) -> None:
    for points in overrides.values():
        for key in points:
            n = sum(_names(p, key) for p in paths)
            if n != 1:
                raise ValueError(f"{key} names {n} images of these sessions, not one")


def _preview(img, path: Path, quads=()) -> None:
    pil = Image.fromarray(np.rint(img.rgb * 255).astype(np.uint8))
    pil.thumbnail((PREVIEW_SIDE, PREVIEW_SIDE))
    s, draw = pil.width / img.width, ImageDraw.Draw(pil)
    for quad in quads:
        draw.polygon([tuple((p + 0.5) * s) for p in quad], outline=(255, 0, 255))
    pil.save(path, "JPEG", quality=90)


def _sheet_quads(fits) -> list[np.ndarray]:
    corners = [chart.FIDUCIALS_MM[i] for i in (0, 1, 3, 2)]
    return [map_mm(f, corners) for f in fits]


def _checker_values(patches, space: str) -> tuple[dict, dict]:
    """(values for cells, the full patch tables)"""
    rows = bp.grey_snr(patches)
    de = {mode: bp.delta_e(patches, space, mode) for mode in ("exposure", "whitebalanced", "none")}
    b = bp.brightness_black(patches, space)
    out = {"meanDe": de["exposure"]["meanDe"], "meanDc": de["exposure"]["meanDc"], "meanDeWhiteBalanced": de["whitebalanced"]["meanDe"],
           "meanDeAsRendered": de["none"]["meanDe"], "B": b["B"], "K": b["K"], "brightnessAbs": abs(b["B"]), "blackAbs": abs(b["K"])}
    for row in rows:
        value = bc.CRUSHED if row.get("crushed") else row["snrSDb"]
        out["snrS" if row["patch"] == HEADLINE_PATCH else f"snrS{row['patch']}"] = value
        if row["patch"] == HEADLINE_PATCH and row["snrDb"] is not None:
            out["snr"] = row["snrDb"]
    return out, {"grey": rows, "deltaE": de}


def _central_half(h: int, w: int) -> View:
    return View((w // 4, h // 4, w - w // 4, h - h // 4), 1.0, False)


def analyse_image(path: Path, setup: Setup, overrides: dict, previews: Path | None = None, view: View | None = None) -> dict:
    """Everything setup.metrics asks of one picture except acutance, which needs all apps' chart scales. "values" holds the metrics,
    "reason" what failed; one failure leaves the other metrics standing. Keys starting with "_" are for this module only."""
    path = Path(path)
    out = {"analysed": False, "reason": None, "values": {}}
    try:
        img = bench_image.load(path)
    except bench_image.UnsupportedImage as e:
        return {**out, "reason": str(e), "unreadable": True}
    values, reasons, wanted = out["values"], [], set(setup.metrics)
    out |= {"width": img.width, "height": img.height, "space": img.space, "exif": bench_image.exif_summary(img)}

    def preview(kind, draw):
        if previews is not None:
            draw(previews / f"{setup.id}_{path.parent.name}_{path.stem}_{kind}.jpg")

    needs_y = wanted & {"chart", "keeper", "wedge", "stars"}
    y = bench_image.luminance(img) if needs_y else None
    if wanted & {"chart", "keeper"}:
        fit = locate_chart(y, _override(overrides, "fiducials", path))
        preview("chart", lambda p: _preview(img, p, _sheet_quads([fit]) if fit else ()))
        if fit is None:
            reasons.append("chart not found")
        else:
            r = br.chart_resolution(y, fit, None)
            values |= {k: r[k] for k in ("mtf50Mm", "lwph", "overshootMax") if r[k] is not None}
            out |= {"_fit": fit, "residualPx": fit.residual_px, "pxPerMm": fit.px_per_mm, "edges": r["edges"]}
            if r["mtf50Mm"] is None:
                reasons.append("too few usable chart edges")
    if "checker" in wanted:
        try:
            found = colorchecker.detect(img, _override(overrides, "checkerCorners", path))
            preview("checker", lambda p: colorchecker.preview(img, found, p))
            v, out["checker"] = _checker_values(colorchecker.sample(img, found), img.space)
            values |= v
        except colorchecker.CheckerError as e:
            preview("checker", lambda p: _preview(img, p))
            reasons.append(str(e))
    if "wedge" in wanted:
        fits = locate_wedge_sheets(y, _override(overrides, "fiducials", path))
        preview("wedge", lambda p: _preview(img, p, _sheet_quads(fits) if fits else ()))
        if fits is None:
            reasons.append("wedge sheets not found")
        else:
            out["residualPx"] = max(f.residual_px for f in fits)
            try:
                out["_wedge"] = bp.wedge_patches(img, *fits)
            except ValueError as e:
                reasons.append(str(e))
    if "clipping" in wanted:
        if view is None:
            reasons.append("the picture does not match the reference picture's view")
        else:
            values["clippedFraction"] = bp.clipped_fraction(img.rgb[::-1, ::-1] if view.turned else img.rgb, view.region)
    if "stars" in wanted:
        view = view or _central_half(*y.shape)
        m = bench_astro.star_metrics(y[::-1, ::-1] if view.turned else y, view.region, view.scale)
        found = {"starCount": m["count"], "fwhm": m["medianFwhmRefPx"], "skyNoise": m["skyNoise"], "skyLevel": m["skyLevel"]}
        values |= {k: v for k, v in found.items() if v is not None}
    if "hotPixels" in wanted:
        values["hotAfter"] = bench_astro.output_hot_pixels(img.rgb)
    return out | {"analysed": not reasons, "reason": "; ".join(reasons) or None}


def _view(box, fit: SimilarFit, shape) -> View:
    h, w = shape
    x0, y0, x1, y1 = box
    region = (max(0, round(fit.scale * x0 + fit.tx)), max(0, round(fit.scale * y0 + fit.ty)),
              min(w, round(fit.scale * x1 + fit.tx)), min(h, round(fit.scale * y1 + fit.ty)))
    return View(region, fit.scale, fit.rotated180)


def _scene_views(records: list[dict]) -> dict[Path, View]:
    """Views of pictures without a chart, matched to the first EdgeCam picture (spec 6.4). Pictures that do not match are left out."""
    def luminance(record):
        try:
            return bench_image.luminance(bench_image.load(record["path"]))
        except bench_image.UnsupportedImage:
            return None

    reference = None
    for record in sorted(records, key=lambda r: r["app"] != "edgecam"):
        reference = luminance(record)
        if reference is not None:
            break
    found = {}
    for record in records:
        y = luminance(record)
        fit = None if y is None else fit_similar(reference, y)
        if fit is not None:
            found[record["path"]] = (y.shape, fit)
    if not found:
        return {}
    try:
        box = common_region(reference.shape, list(found.values()))
    except ValueError:
        return {}
    return {path: _view(box, fit, shape) for path, (shape, fit) in found.items()}


def _chart_views(records: list[dict]) -> dict[Path, View]:
    """The same for chart pictures, from where the chart lies in each."""
    located = [r for r in records if "_fit" in r]
    if not located:
        return {}
    reference = next((r for r in located if r["app"] == "edgecam"), located[0])
    middle = np.array(chart.CHART_MM) / 2
    found = {}
    for r in located:
        if r["_fit"].rotation == reference["_fit"].rotation:
            s = r["pxPerMm"] / reference["pxPerMm"]
            t = map_mm(r["_fit"], middle) - s * map_mm(reference["_fit"], middle)
            found[r["path"]] = ((r["height"], r["width"]), SimilarFit(s, float(t[0]), float(t[1]), False, 1.0))
    box = common_region((reference["height"], reference["width"]), list(found.values()))
    return {path: _view(box, fit, shape) for path, (shape, fit) in found.items()}


def _second_pass(records: list[dict], setup: Setup) -> None:
    """What needs the whole setup: acutance at the common magnification, and the darkest part of night pictures."""
    located = [r for r in records if "_fit" in r]
    texture, night = setup.id in ACUTANCE_SETUPS, setup.id in NIGHT_SETUPS
    if not located or not (texture or night):
        return
    rho_ref = float(np.median([r["pxPerMm"] for r in located]))
    views = _chart_views(records) if night else {}
    for r in located:
        y = bench_image.luminance(bench_image.load(r["path"]))
        if texture:
            try:
                r["values"]["acutance"] = br.acutance_common(y, r["_fit"], rho_ref)
            except ValueError as e:
                r["analysed"], r["reason"] = False, "; ".join(filter(None, [r["reason"], f"texture: {e}"]))
        if r["path"] in views:
            r["values"]["lowY"] = bp.low_percentile_y(y, views[r["path"]].region)


def _wedge_calibration(records: list[dict], flags: list[str]) -> tuple[np.ndarray | None, str]:
    found, reason = [], "no RAW picture of WEDGE-CAL"
    for r in records:
        try:
            reflectance, warnings = bp.wedge_reflectance(r["path"])
        except (OSError, ValueError) as e:
            reason = f"wedge calibration failed: {e}"
            continue
        found.append(reflectance)
        flags += [f"{r['file']}: {w}" for w in warnings]
    return (np.mean(found, axis=0), "") if found else (None, reason)


def _dynamic_range(records: list[dict], reflectance, reason: str, flags: list[str]) -> None:
    for r in records:
        if "_wedge" not in r:
            continue
        lux, dark = r["lux"]
        why = reason if reflectance is None else "" if lux and dark else "no lux readings of both sheets"
        if why:
            r["analysed"], r["reason"] = False, why
            continue
        d = bp.dynamic_range(*r["_wedge"], reflectance, lux, dark)
        r["dynamicRange"] = d
        r["values"] |= {k: d[k] for k in ("dr1", "dr10", "clippedSteps") if d[k] is not None}
        if d["dr1"] is None:
            r["analysed"], r["reason"] = False, "no wedge step is measurable"
        if d["dr1LowerBound"]:
            flags.append(f"{r['file']}: dynamic range is at least {d['dr1']:.1f} stops; no step fell below SNR 1")


def _why_empty(records: list[dict], setup: Setup, metric: str, n: int) -> str:
    if not records:
        return f"no photos of {setup.id}"
    reasons = sorted({r["reason"] for r in records if metric not in r["values"] and r["reason"]})
    return f"only {n} of {setup.shots[records[0]['app']]} shots usable" + (f" ({'; '.join(reasons)})" if reasons else "")


def group_cells(records: list[dict], setups: dict[str, Setup], review: dict | None) -> tuple[dict, dict, dict]:
    """(cells {metric: {condition: {app: Cell}}}, reasons {(metric, condition, app): text} for the empty ones, extra tables). Medians
    over shots need two shots; counts over a fixed number of shots (keeper, ghosts) need all of them, or they would not compare."""
    cells, reasons, extra = {}, {}, {"flags": [], "notKept": [], "keepManual": {}}
    by = {}
    for r in records:
        by.setdefault((r["setup"], r["app"]), []).append(r)

    def put(metric, condition, app, values):
        cells.setdefault(metric, {}).setdefault(condition, {})[app] = Cell(values)

    for setup in setups.values():
        for app in (a for a in APPS if setup.shots[a] > 0):
            mine, expected = by.get((setup.id, app), []), setup.shots[app]
            for kind in setup.metrics:
                for metric in METRICS.get(kind, []) + INFORMATION.get(kind, []):
                    if (metric == "acutance" and setup.id not in ACUTANCE_SETUPS) or (metric == "lowY" and setup.id not in NIGHT_SETUPS):
                        continue
                    values = [r["values"][metric] for r in mine if metric in r["values"]]
                    if len(values) < min(MIN_SHOTS, expected):
                        reasons[metric, setup.id, app] = _why_empty(mine, setup, metric, len(values))
                        continue
                    put(metric, setup.id, app, values)
                    if len(values) < expected and metric in bc.RULES:
                        extra["flags"].append(f"{metric} {setup.id} {app}: {len(values)} of {expected} shots")
    for setup in setups.values():
        for app in (a for a in APPS if setup.shots[a] > 0):
            expected = setup.shots[app]
            if "keeper" in setup.metrics:
                readable = [r for r in by.get((setup.id, app), []) if not r.get("unreadable")][:expected]
                tripod = cells.get("mtf50Mm", {}).get(KEEPER_REFERENCE, {}).get(app)
                if len(readable) < expected:
                    reasons["keeper", setup.id, app] = f"{len(readable)} of {expected} shots" if readable else f"no photos of {setup.id}"
                elif tripod is None:
                    reasons["keeper", setup.id, app] = f"no tripod reference from {KEEPER_REFERENCE}"
                else:
                    reference, kept = bc.summarise(tripod)["median"], 0
                    for r in readable:
                        ok, why = br.keeper(r["values"].get("mtf50Mm"), reference)
                        kept += ok
                        if not ok:
                            extra["notKept"].append({"app": app, "n": r["n"], "file": r["file"], "reason": r["reason"] or why})
                    put("keeper", setup.id, app, [kept])
                manual = (review or {}).get("keep", {}).get(app)
                if manual:
                    extra["keepManual"][app] = [sum(manual), len(manual)]
            if "ghosts" in setup.metrics:
                counts = (review or {}).get("ghosts", {}).get(setup.id, {}).get(app, [])
                if len(counts) < expected:
                    reasons["ghosts", setup.id, app] = f"{len(counts)} of {expected} shots reviewed" if review else "no blind review"
                else:
                    put("ghosts", setup.id, app, [sum(counts[:expected])])
    return cells, reasons, extra


def _thermal(session_dirs: list[Path], cells: dict, reasons: dict, flags: list[str]) -> list[dict]:
    """Temperature rise per app from the log's phases 1 to 3; the log with the most phases counts, the newest of equals."""
    logs = []
    for path in sorted((p for d in session_dirs for p in (Path(d) / "thermal").glob("*.csv")), key=lambda p: p.name):
        try:
            logs.append((path, bench_astro.read_thermal_csv(path)))
        except ValueError as e:
            flags.append(f"thermal log refused: {e}")
    phases = {}
    if logs:
        path, found = max(reversed(logs), key=lambda item: len(item[1]))
        phases = {p.phase: p for p in found}
        if len(logs) > 1:
            flags.append(f"{len(logs)} thermal logs; {path.name} was used")
    table, first = [], None
    for phase, p in sorted(phases.items()):
        s = bench_astro.thermal_summary(p, (0, 5, 10, THERMAL_MINUTES))
        app = THERMAL_PHASES.get(phase)
        table.append({**s, "atMin": {str(m): v for m, v in s["atMin"].items()}, "phase": phase, "app": app})
        if app is None or s["atMin"][THERMAL_MINUTES] is None:
            continue
        # Runs differ in length; only the first 15 minutes of each count.
        c = p.battery_c[np.isfinite(p.battery_c) & (p.t_s <= THERMAL_MINUTES * 60)]
        cells.setdefault("tempRise", {}).setdefault("THERMAL", {})[app] = Cell([max(float(c.max()), s["atMin"][THERMAL_MINUTES]) - float(c[0])])
        first = float(c[0]) if first is None else first
        if abs(float(c[0]) - first) > MAX_START_DIFFERENCE_C:
            flags.append(f"the thermal run of {app} started {abs(float(c[0]) - first):.1f} degrees C away from the first run")
    for phase, app in THERMAL_PHASES.items():
        if app not in cells.get("tempRise", {}).get("THERMAL", {}):
            reasons["tempRise", "THERMAL", app] = f"phase {phase} of the thermal log has no battery reading over 15 minutes" if logs else "no thermal log"
    return table


def _jobs_by_image(jobs_dir: Path | None) -> dict[int, dict]:
    """Job records by the MediaStore id at the end of their outputUri; that is the id the session tool records for each image."""
    out = {}
    for job in m3_timing.load_jobs(jobs_dir) if jobs_dir is not None else []:
        tail = str(job.get("outputUri") or "").rsplit("/", 1)[-1]
        if tail.isdigit():
            out[int(tail)] = job
    return out


def _hot_before(records: list[dict], jobs: dict[int, dict], jobs_dir: Path | None) -> dict:
    """Hot pixels in frame 0 of EdgeCam's covered-lens burst, one number for all apps because they share the sensor."""
    for r in (r for r in records if r["setup"] == "ASTRO-CAP" and r["app"] == "edgecam"):
        name = Path(((jobs.get(r["id"]) or {}).get("input") or {}).get("folder") or "").name
        folder = Path(jobs_dir).parent / "bursts" / name if jobs_dir is not None and name else None
        if folder is None or not (folder / "burst.json").is_file():
            continue
        try:
            manifest = burst.load_manifest(folder)
            cfa = manifest["cfa"]
            return {"count": bench_astro.raw_hot_pixels(folder / manifest["frames"][0]["file"], cfa), "reason": None}
        except (KeyError, IndexError, OSError, ValueError) as e:
            return {"count": None, "reason": f"input burst {name} cannot be read: {e!r}"}
    return {"count": None, "reason": "no input burst of EdgeCam's ASTRO-CAP picture"}


def _load_sessions(session_dirs: list[Path]) -> list[tuple[Path, dict]]:
    out = []
    for d in map(Path, session_dirs):
        path = d / "session.json"
        if not path.is_file():
            raise ValueError(f"{path} is missing")
        out.append((d, json.loads(path.read_text())))
    return out


def _setup_info(sessions, flags: list[str]) -> dict:
    versions = {a: sorted({d["versions"][a] for _, d in sessions if d.get("versions", {}).get(a)}) for a in APPS}
    fingerprints = sorted({d["fingerprint"] for _, d in sessions if d.get("fingerprint")})
    flags += [f"{bc.APP_NAMES[a]} changed version between sessions: {', '.join(v)}" for a, v in versions.items() if len(v) > 1]
    if len(fingerprints) > 1:
        flags.append("the phone's build changed between sessions")
    lux = []
    for folder, d in sessions:
        latest = {}
        for m in d.get("marks", []):
            lux.append({"session": d["session"], **{k: m.get(k) for k in ("setup", "phase", "lux", "luxDark")}})
            if m["phase"] == "before":
                latest[m["setup"]] = {"before": m}
            elif m["setup"] in latest:
                latest[m["setup"]]["after"] = m
        for setup, pair in latest.items():
            if "after" not in pair:
                continue
            drift = [abs(pair["after"][k] / pair["before"][k] - 1) for k in ("lux", "luxDark") if pair["before"].get(k) and pair["after"].get(k) is not None]
            if drift and max(drift) > MAX_LUX_DRIFT:
                flags.append(f"the light of {setup} drifted by {max(drift):.0%} and the setup was not repeated")
    dates = [{"session": d["session"], "folder": f.name, "date": datetime.datetime.fromtimestamp(d["startMs"] / 1000, datetime.timezone.utc).date().isoformat()}
             for f, d in sessions]
    return {"sessions": dates, "fingerprints": fingerprints, "versions": versions, "lux": lux, "checkerReference": colour.CHECKER_REFERENCE}


def _tuned_info(path: Path) -> dict:
    out = {"version": None, "sha256": None, "error": None}
    if Path(path).is_file():
        out["sha256"] = hashlib.sha256(Path(path).read_bytes()).hexdigest()
    if tuned_params is None:
        out["error"] = MODULE_MISSING
    else:
        try:
            out["version"] = tuned_params.load(path)["version"]
        except (OSError, ValueError) as e:
            out["error"] = str(e)
    return out


def _json_cell(cell: Cell) -> dict:
    return {"values": cell.values, **bc.summarise(cell)}


def _comparisons(cells: dict) -> list[dict]:
    out = []
    for metric in (m for m in bc.RULES if m in cells):
        for condition, by_app in cells[metric].items():
            for a, b in (("edgecam", "stock"), ("edgecam", "gcam"), ("stock", "gcam")):
                outcome, margin = bc.compare(metric, by_app.get(a, Cell()), by_app.get(b, Cell()))
                unit = bc.LABELS[metric][1]
                out.append({"metric": metric, "condition": condition, "a": a, "b": b, "outcome": outcome, "margin": margin, "unit": unit,
                            "sentence": bc.sentence(metric, condition, a, b, outcome, margin, unit)})
    return out


def _records(sessions, setups: dict[str, Setup], flags: list[str]) -> tuple[list[dict], list[dict]]:
    """(photos, wedge calibration DNGs) of the benchmark setups, each with the light its setup was marked with."""
    photos, calibration = [], []
    for folder, doc in sessions:
        lux = {m["setup"]: (m.get("lux"), m.get("luxDark")) for m in doc.get("marks", []) if m["phase"] == "before"}
        for item in doc.get("images", []):
            if item["setup"] not in setups:
                if item["setup"] not in {s.id for s in shot_list.load()[1]}:
                    flags.append(f"{item['file']}: unknown setup {item['setup']}")
                continue
            r = {"setup": item["setup"], "app": item["app"], "n": item["n"], "file": item["file"], "session": doc["session"], "id": item.get("_id"),
                 "path": folder / item["file"], "lux": lux.get(item["setup"], (None, None))}
            if item.get("kind", "photo") == "photo":
                photos.append(r)
            elif "wedgeCalibration" in setups[item["setup"]].metrics:
                calibration.append(r)
    return photos, calibration


def analyse_sessions(session_dirs: list[Path], out: Path, overrides: dict, review: dict | None, tuned_path: Path,
                     jobs_dir: Path | None = None) -> dict:
    """bench.json's content. overrides: {"fiducials" | "checkerCorners": {image name: points}}. Previews go to out/previews. jobs_dir is
    only needed for the hot pixels before processing, whose burst is looked up beside it in bursts/."""
    flags, sessions = [], _load_sessions(session_dirs)
    setups = {s.id: s for s in shot_list.load()[1] if "tuning" not in s.metrics}
    photos, calibration = _records(sessions, setups, flags)
    _check_overrides(overrides, [r["path"] for r in photos])
    previews = Path(out) / "previews"
    previews.mkdir(parents=True, exist_ok=True)
    for setup in setups.values():
        mine = [r for r in photos if r["setup"] == setup.id]
        # Ghosts are counted by eye, temperatures come from the log, and WEDGE-CAL's JPEGs only accompany the RAW.
        if not mine or not set(setup.metrics) & {*METRICS, "keeper"}:
            for r in mine:
                r |= {"analysed": True, "reason": None, "values": {}}
            continue
        views = _scene_views(mine) if {"clipping", "stars"} & set(setup.metrics) else {}
        if "stars" in setup.metrics and len(views) < len(mine):
            views = {}
            flags.append(f"{setup.id}: the pictures could not be matched to one view; the central half of each frame was used")
        for r in mine:
            r |= analyse_image(r["path"], setup, overrides, previews, views.get(r["path"]))
        _second_pass(mine, setup)
        if "wedge" in setup.metrics:
            _dynamic_range(mine, *_wedge_calibration(calibration, flags), flags)
    cells, reasons, extra = group_cells(photos, setups, review)
    thermal = _thermal([d for d, _ in sessions], cells, reasons, flags)
    jobs = _jobs_by_image(jobs_dir)
    used = [jobs[r["id"]] for r in photos if r["app"] == "edgecam" and r["id"] in jobs]
    own_day = {}
    for metric in ("B", "K"):
        for app in APPS:
            day = cells.get(metric, {}).get(OWN_DAY, {}).get(app)
            for condition in NIGHT_SETUPS:
                night = cells.get(metric, {}).get(condition, {}).get(app)
                if day and night:
                    own_day.setdefault(f"{metric} less the app's own {OWN_DAY}", {}).setdefault(condition, {})[app] = Cell(
                        [bc.summarise(night)["median"] - bc.summarise(day)["median"]])

    def as_json(names):
        return {m: {c: {a: _json_cell(cell) for a, cell in by_app.items()} for c, by_app in cells[m].items()} for m in names if m in cells}

    information = as_json(m for m in cells if m not in bc.RULES)
    information |= {m: {c: {a: _json_cell(cell) for a, cell in by_app.items()} for c, by_app in v.items()} for m, v in own_day.items()}
    public = [{k: v for k, v in r.items() if not k.startswith("_") and k not in ("path", "id", "lux")} for r in photos]
    for r in public:
        r.pop("unreadable", None)
    result = {
        "schemaVersion": 1, "setup": {**_setup_info(sessions, flags), "calibration": sorted({j["calibration"] for j in used if j.get("calibration")})},
        "tunedParams": _tuned_info(tuned_path), "cells": as_json(bc.RULES), "information": information, "comparisons": _comparisons(cells),
        "modes": {m: {o: bc.mode_verdict(cells, m, o) for o in bc.OPPONENTS} for m in bc.MODES}, "success": bc.success(cells),
        "notMeasured": [{"metric": m, "condition": c, "app": a, "reason": why} for (m, c, a), why in reasons.items() if m in bc.RULES],
        "notAnalysed": [{k: r[k] for k in ("setup", "app", "n", "file", "reason")} for r in public if not r["analysed"]],
        "residualFlags": [{k: r[k] for k in ("setup", "app", "n", "file", "residualPx")} for r in public if r.get("residualPx", 0) > MAX_RESIDUAL_PX],
        "notKept": extra["notKept"], "keepManual": extra["keepManual"], "thermal": thermal, "hotPixelsBefore": _hot_before(photos, jobs, jobs_dir),
        "flags": flags + extra["flags"], "images": public, "previews": previews.name,
    }
    return _plain(result)


def _plain(v):
    """JSON types only; a number that is not finite becomes null."""
    if isinstance(v, dict):
        return {str(k): _plain(x) for k, x in v.items()}
    if isinstance(v, (list, tuple)):
        return [_plain(x) for x in v]
    if isinstance(v, np.generic):
        v = v.item()
    return None if isinstance(v, float) and not math.isfinite(v) else v


def check_tuned_version(session_dirs: list[Path], jobs_dir: Path, tuned_path: Path) -> str | None:
    """Why the sessions may not be analysed with this tuned file, or None: every EdgeCam benchmark picture must come from a job with the
    file's version. A picture without a job record is refused too, because its version is unknown."""
    if tuned_params is None:
        return MODULE_MISSING
    version = tuned_params.load(tuned_path)["version"]
    jobs, problems = _jobs_by_image(jobs_dir), []
    benchmark = {s.id for s in shot_list.load()[1] if "tuning" not in s.metrics}
    for _, doc in _load_sessions(session_dirs):
        for item in doc.get("images", []):
            if item["app"] != "edgecam" or item.get("kind", "photo") != "photo" or item["setup"] not in benchmark:
                continue
            job = jobs.get(item.get("_id"))
            if job is None:
                problems.append(f"{item['file']}: no job record (pull them with tools/pull.sh --jobs)")
            elif job.get("tunedParamsVersion") != version:
                problems.append(f"{item['file']}: job {job['jobId']} used tuned params version {job.get('tunedParamsVersion')}")
    return f"the tuned file is version {version}, but\n" + "\n".join(problems) if problems else None

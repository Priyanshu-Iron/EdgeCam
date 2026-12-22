"""The M7 report as Markdown (spec 11.3), generated from bench.json. Every sentence with a number comes from the analysis."""
from . import bench_compare as bc
from .bench_compare import APPS, OPPONENTS

HEADERS = {"edgecam": "EdgeCam", "stock": "Stock", "gcam": "GCam"}
CRITERION = {"met": "met: EdgeCam beats both the stock camera and GCam in HDR, Night and Astro",
             "not met": "not met: EdgeCam does not beat both opponents in HDR, Night and Astro",
             "not decided": "not decided: at least one mode could not be judged"}
INFORMATION_NAMES = {
    "snr": "Plain SNR, dB", "lwph": "MTF50, line widths per picture height", "overshootMax": "Largest edge overshoot", "lowY": "0.5th percentile of Y",
    "meanDeWhiteBalanced": "Mean Delta E after white balance", "meanDeAsRendered": "Mean Delta E as rendered", "meanDc": "Mean Delta E without lightness",
    "B": "Brightness error B, L*", "K": "Black level error K, L*", "dr10": "Dynamic range to SNR 10, stops", "skyLevel": "Sky background",
}


def _text(v) -> str:
    return str(v).replace("|", "\\|").replace("\n", " ")


def _number(v) -> str:
    if v is None:
        return "-"
    if isinstance(v, str):
        return _text(v)
    return f"{v:.4g}" if abs(v) < 1000 else f"{v:.0f}"


def _table(header: list[str], rows: list[list]) -> list[str]:
    return ["| " + " | ".join(header) + " |", "|" + "---|" * len(header)] + ["| " + " | ".join(_text(c) for c in row) + " |" for row in rows] + [""]


def _cell(cell: dict | None) -> str:
    if not cell or not cell["n"]:
        return "not measured"
    if cell["crushed"]:
        return "crushed"
    if cell["n"] == 1:
        return _number(cell["median"])
    return f"{_number(cell['median'])} (range {_number(cell['range'])}, {cell['n']} shots)"


def _winner(comparisons: list[dict]) -> str:
    """The app that beats both others; otherwise there is no single winner."""
    beaten = {a: 0 for a in APPS}
    for c in comparisons:
        if c["outcome"] in ("win", "loss"):
            beaten[c["a"] if c["outcome"] == "win" else c["b"]] += 1
    best = [a for a, n in beaten.items() if n == 2]
    return HEADERS[best[0]] if best else "none"


def _verdict(bench: dict) -> list[str]:
    s = bench["success"]
    out = ["## Verdict", "", f"The success criterion is {CRITERION[s['verdict']]}.", ""]
    out += [f"- {_text(r)}" for r in s["reasons"]] + ([""] if s["reasons"] else [])
    rows = []
    for mode, by in bench["modes"].items():
        for o in OPPONENTS:
            v = by[o]
            metric, condition = bc.MODES[mode]["primary"]
            rows.append([bc.MODE_NAMES[mode], HEADERS[o], v["verdict"], v["wins"], v["losses"], v["ties"],
                         f"{bc.LABELS[metric][0]} at {condition}: {v['primary']}"])
    out += _table(["Mode", "Against", "EdgeCam", "Wins", "Losses", "Ties", "Primary metric"], rows)
    out += ["2x is reported but is not part of the criterion.", "", "### Where EdgeCam loses", ""]
    losses = [c["sentence"] for c in bench["comparisons"] if c["a"] == "edgecam" and c["outcome"] == "loss"]
    out += [f"- {x}" for x in losses] if losses else ["EdgeCam loses on no measured metric. Metrics that were not measured are listed further down."]
    return out + [""]


def _setup(bench: dict) -> list[str]:
    s, tuned = bench["setup"], bench["tunedParams"]
    out = ["## Setup", "", f"- Phone build: {_text(', '.join(s['fingerprints']) or 'not recorded')}"]
    out += [f"- {HEADERS[a]} version: {_text(', '.join(s['versions'].get(a, [])) or 'not recorded')}" for a in APPS]
    out.append(f"- Tuned params: version {_number(tuned['version'])}, SHA-256 {tuned['sha256'] or 'not available'}"
               + (f" ({_text(tuned['error'])})" if tuned.get("error") else ""))
    out.append(f"- Calibration: {_text(', '.join(s.get('calibration', [])) or 'not recorded')}")
    out.append(f"- ColorChecker reference: {s['checkerReference']}")
    out += [f"- Session {x['session']}: {x['date']}" for x in s["sessions"]]
    out += ["- What was compared: the picture each app saves, decoded as SDR. HDR gain maps were not compared.", ""]
    if s["lux"]:
        out += ["### Lux readings", ""]
        out += _table(["Session", "Setup", "Read", "Lux", "Lux of the dark sheet"],
                      [[m["session"], m["setup"], m["phase"], _number(m["lux"]), _number(m["luxDark"])] for m in s["lux"]])
    exposures = [i for i in bench["images"] if i.get("exif") and i["n"] == 1]
    if exposures:
        out += ["### Exposure of the first shot of each cell", ""]
        out += _table(["Setup", "App", "Exposure, s", "ISO"],
                      [[i["setup"], HEADERS[i["app"]], _number(i["exif"].get("ExposureTime")), _number(i["exif"].get("ISOSpeedRatings"))] for i in exposures])
    if bench["flags"]:
        out += ["### Flags", ""] + [f"- {_text(f)}" for f in bench["flags"]] + [""]
    return out


def _flat(v, prefix: str = "") -> dict:
    if isinstance(v, dict):
        out = {}
        for k, x in v.items():
            out |= _flat(x, f"{prefix}{k}." if isinstance(x, dict) else f"{prefix}{k}")
        return out
    return {prefix: v}


def _tuning(tuning: dict | None) -> list[str]:
    """tuning.json: {"modes": {mode: {"heldOut", "choice", "stages": [{"stage", "candidates": [{...}]}]}}}; unknown fields are shown too."""
    out = ["## Tuning", ""]
    modes = (tuning or {}).get("modes") or {}
    if not modes:
        return out + ["The tuning sweep has not been run, or its file holds no modes.", ""]
    for mode, m in modes.items():
        out += [f"### {bc.MODE_NAMES.get(mode, mode)}", ""]
        out += [f"- {k}: {_text(v)}" for k, v in m.items() if k != "stages"] + [""]
        for stage in m.get("stages", []):
            rows = [{k: v for k, v in _flat(c).items() if not isinstance(v, list)} for c in stage.get("candidates", [])]
            columns = list(dict.fromkeys(k for r in rows for k in r))
            out += [f"Stage {stage.get('stage')}" + (f", chosen: {_text(stage['choice'])}" if "choice" in stage else "") + ":", ""]
            out += _table(columns, [[_number(r.get(c)) if not isinstance(r.get(c), bool) else r[c] for c in columns] for r in rows]) if rows else []
    return out


def _metric(bench: dict, metric: str) -> list[str]:
    name, unit = bc.LABELS[metric]
    direction = f"{unit + ', ' if unit else ''}{bc.RULES[metric].better} is better"
    rows, sentences = [], []
    for condition, by_app in bench["cells"][metric].items():
        pairs = [c for c in bench["comparisons"] if c["metric"] == metric and c["condition"] == condition]
        rows.append([condition, *(_cell(by_app.get(a)) for a in APPS), _winner(pairs)])
        sentences += [f"- {c['sentence']}" for c in pairs]
    return [f"## {name[0].upper() + name[1:]}", "", f"Medians; {direction}.", "", *_table(["Condition", *HEADERS.values(), "Winner"], rows), *sentences, ""]


def _information(bench: dict) -> list[str]:
    out = []
    if bench["information"]:
        rows = [[INFORMATION_NAMES.get(m, f"SNR at patch {m[4:]}, dB" if m.startswith("snrS") else m), condition, *(_cell(by_app.get(a)) for a in APPS)]
                for m, conditions in bench["information"].items() for condition, by_app in conditions.items()]
        out += ["## Further measurements", "", "These do not enter any verdict.", "", *_table(["Measurement", "Condition", *HEADERS.values()], rows)]
    before = bench["hotPixelsBefore"]
    out += ["### Hot pixels before processing", "",
            f"{before['count']} in EdgeCam's first RAW frame with the lens covered; the sensor is the same for all three apps."
            if before["count"] is not None else f"Not measured: {_text(before['reason'])}.", ""]
    if bench["thermal"]:
        minutes = list(bench["thermal"][0]["atMin"])
        out += ["### Battery temperature per run, degrees C", ""]
        out += _table(["Phase", "App", *(f"{m} min" for m in minutes), "Rise over the whole run", "Highest status", "Lowest headroom"],
                      [[p["phase"], HEADERS.get(p["app"], "astro photos"), *(_number(p["atMin"][m]) for m in minutes), _number(p["rise"]),
                        _number(p["maxStatus"]), _number(p["minHeadroom"])] for p in bench["thermal"]])
    if bench["keepManual"]:
        out += ["### Kept by eye in the blind review", "", *_table(["App", "Kept", "Reviewed"], [[HEADERS[a], *v] for a, v in bench["keepManual"].items()])]
    if bench["notKept"]:
        out += ["### Handheld shots that do not count as keepers", ""]
        out += _table(["App", "Shot", "Image", "Reason"], [[HEADERS[k["app"]], k["n"], k["file"], k["reason"]] for k in bench["notKept"]])
    return out


def render(bench: dict, tuning: dict | None, notes: str | None) -> str:
    out = ["# M7 report", "", "Generated by `tools/m7_report.py`. Do not edit numbers or sentences by hand.", ""]
    out += _verdict(bench) + _setup(bench) + _tuning(tuning)
    for metric in (m for m in bc.RULES if m in bench["cells"]):
        out += _metric(bench, metric)
    out += _information(bench)
    out += ["## Not measured", ""]
    rows = [[bc.LABELS[m["metric"]][0], m["condition"], HEADERS[m["app"]], m["reason"]] for m in bench["notMeasured"]]
    out += _table(["Metric", "Condition", "App", "Reason"], rows) if rows else ["Everything was measured.", ""]
    out += ["## Not analysed", ""]
    rows = [[i["setup"], HEADERS[i["app"]], i["n"], i["file"], i["reason"]] for i in bench["notAnalysed"]]
    out += _table(["Setup", "App", "Shot", "Image", "Reason"], rows) if rows else ["Every picture was analysed.", ""]
    if bench["residualFlags"]:
        out += ["### Registration residual above 2 px", ""]
        out += _table(["Setup", "App", "Shot", "Image", "Residual, px"],
                      [[i["setup"], HEADERS[i["app"]], i["n"], i["file"], _number(i["residualPx"])] for i in bench["residualFlags"]])
    out += [f"Detection previews are in the `{bench['previews']}` folder of the analysis output.", "", "## Visual notes", ""]
    out.append(notes.strip("\n") if notes and notes.strip() else "None.")
    return "\n".join(out) + "\n"

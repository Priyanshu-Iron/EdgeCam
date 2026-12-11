"""M3 job timing: derive durations from job records, summarise per hot path, apply the D10 rule (spec 7, 9)."""
import json
import statistics
from pathlib import Path

DURATIONS = ("shutter_to_saved", "shutter_to_shutter", "capture", "burst_write", "queue_wait", "prepare", "pipeline",
             "encode", "save")
# D10 constants, as written in the spec: do not tune after seeing numbers.
D10_MIN_SHOTS = 5
D10_FOLDER_MAX_MS = 4000
D10_FOLDER_EXTRA_MAX_MS = 500
RULE_TEXT = ("folder stays the default iff T_folder <= 4000 ms and T_folder - T_mem <= 500 ms "
             "(medians of shutter-to-saved, at least 5 shots per path)")


def load_jobs_with_skipped(folder: Path):
    jobs, skipped = [], []
    for p in sorted(Path(folder).glob("*.json")):
        try:
            doc = json.loads(p.read_text())
        except (OSError, ValueError) as e:
            skipped.append(f"{p.name}: unreadable ({e})")
            continue
        if not isinstance(doc, dict) or doc.get("schemaVersion") != 1:
            skipped.append(f"{p.name}: schemaVersion {doc.get('schemaVersion') if isinstance(doc, dict) else '?'} not supported")
            continue
        jobs.append(doc)
    return jobs, skipped


def load_jobs(folder: Path) -> list:
    return load_jobs_with_skipped(folder)[0]


def _diff(t, a, b):
    x, y = t.get(a), t.get(b)
    return None if x is None or y is None else (y - x) / 1e6


def durations_ms(job: dict) -> dict:
    t = job.get("timings") or {}
    # queue wait starts when the job was queued; capture runs from the shutter to frames ready; burst write follows it.
    return {
        "shutter_to_saved": _diff(t, "shutterNs", "savedNs"),
        "shutter_to_shutter": _diff(t, "shutterNs", "shutterReadyNs"),
        "capture": _diff(t, "shutterNs", "framesReadyNs"),
        "burst_write": _diff(t, "framesReadyNs", "burstWrittenNs"),
        "queue_wait": _diff(t, "queuedNs", "startedNs"),
        "prepare": _diff(t, "startedNs", "preparedNs"),
        "pipeline": _diff(t, "preparedNs", "pipelineDoneNs"),
        "encode": _diff(t, "pipelineDoneNs", "encodedNs"),
        "save": _diff(t, "encodedNs", "savedNs"),
    }


def _percentile(values, q):
    v = sorted(values)
    pos = (len(v) - 1) * q
    lo = int(pos)
    hi = min(lo + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (pos - lo)


def summarise(jobs: list, hot_path: str) -> dict:
    failed = [j for j in jobs if j.get("state") == "failed"]
    good = [j for j in jobs if j.get("state") != "failed"]
    per = [durations_ms(j) for j in good]
    median, p90 = {}, {}
    for k in DURATIONS:
        vals = [d[k] for d in per if d[k] is not None]
        median[k] = statistics.median(vals) if vals else None
        p90[k] = _percentile(vals, 0.9) if vals else None
    fps = [j["ringFps"] for j in good if j.get("ringFps") is not None]
    rss = [j["peakRssBytes"] for j in good if j.get("peakRssBytes") is not None]
    return {
        "hot_path": hot_path, "count": len(good), "median": median, "p90": p90,
        "ring_fps_median": statistics.median(fps) if fps else None,
        "peak_rss_max": max(rss) if rss else None,
        "ultra_hdr_count": sum(1 for j in good if j.get("ultraHdr") is True),
        "non_ultra_hdr_count": sum(1 for j in good if j.get("ultraHdr") is False),
        "uncalibrated_count": sum(1 for j in good if j.get("calibration") == "none"),
        "failed_count": len(failed),
    }


def hot_path_verdict(memory_ms: list, folder_ms: list) -> tuple:
    for name, vals in (("memory", memory_ms), ("folder", folder_ms)):
        if len(vals) < D10_MIN_SHOTS:
            return "inconclusive", f"fewer than {D10_MIN_SHOTS} shots on {name} ({len(vals)})"
    t_mem, t_folder = statistics.median(memory_ms), statistics.median(folder_ms)
    diff = t_folder - t_mem
    reason = (f"T_mem = {t_mem:g} ms, T_folder = {t_folder:g} ms, difference {diff:g} ms; rule: {RULE_TEXT}"
              .replace("4000 ms", f"{D10_FOLDER_MAX_MS} ms"))
    if t_folder <= D10_FOLDER_MAX_MS and diff <= D10_FOLDER_EXTRA_MAX_MS:
        return "folder", reason
    return "memory", reason


def budget_verdicts(summary_by_path: dict) -> list:
    out = []

    def upper(label, value, limit, unit):
        if value is None:
            return label, "not measured"
        return label, "met" if value < limit else f"missed by {value - limit:g} {unit}".strip()

    for path, s in summary_by_path.items():
        out.append(upper(f"HDR result median under 4000 ms ({path})", s["median"]["shutter_to_saved"], 4000, "ms"))
        out.append(upper(f"Shutter-to-shutter median under 1000 ms ({path})", s["median"]["shutter_to_shutter"], 1000, "ms"))
        fps = s["ring_fps_median"]
        out.append((f"Ring fps median at least 29.5 ({path})",
                    "not measured" if fps is None else "met" if fps >= 29.5 else f"missed by {29.5 - fps:g} fps"))
        out.append(upper(f"Peak RSS under 1.5e9 bytes ({path})", s["peak_rss_max"], 1.5e9, "bytes"))
    return out


def _f(v):
    return "-" if v is None else f"{v:.0f}"


def render(jobs_dir: Path, summary_by_path: dict, verdict: tuple, notes, jobs=None, skipped=()) -> str:
    jobs = jobs or []
    L = ["# M3 HDR timing report", "", f"Jobs folder: `{jobs_dir}`", ""]
    L += ["## Device and build", ""]
    newest = max(jobs, key=lambda j: j.get("createdAtMs", 0), default=None)
    burst = ((newest or {}).get("pipelineReport") or {}).get("burst") if newest else None
    if burst:
        L += [f"- {k}: {v}" for k, v in burst.items()]
    else:
        L += ["- no pipelineReport.burst in the newest record"]
    L += ["", "## Per path summary", ""]
    for path, s in summary_by_path.items():
        L += [f"### {path} ({s['count']} shots)", "", "| path | duration | median ms | p90 ms |", "|---|---|---|---|"]
        L += [f"| {path} | {k} | {_f(s['median'][k])} | {_f(s['p90'][k])} |" for k in DURATIONS]
        L += [""]
    L += ["## Budgets", "", "| budget | result |", "|---|---|"]
    L += [f"| {b} | {r} |" for b, r in budget_verdicts(summary_by_path)]
    L += ["", "## Hot path verdict", "", f"**{verdict[0]}**", "", verdict[1], ""]
    L += ["## Ultra HDR and calibration", ""]
    for path, s in summary_by_path.items():
        L += [f"- {path}: Ultra HDR {s['ultra_hdr_count']} of {s['count']}, not Ultra HDR {s['non_ultra_hdr_count']}, "
              f"uncalibrated {s['uncalibrated_count']}"]
    L += ["", "## Failures and warnings", ""]
    counts = {}
    for j in jobs:
        msgs = list(j.get("warnings") or [])
        if j.get("error"):
            msgs.append(f"error: {j['error']}")
        for m in msgs:
            counts[m] = counts.get(m, 0) + 1
    L += [f"- failed jobs: {sum(s['failed_count'] for s in summary_by_path.values())}"]
    L += [f"- skipped files: {m}" for m in skipped]
    if counts:
        L += ["", "| message | count |", "|---|---|"] + [f"| {m} | {n} |" for m, n in sorted(counts.items())]
    L += ["", "## Notes", "", notes or "(none)", ""]
    return "\n".join(L)

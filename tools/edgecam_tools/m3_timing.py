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


def _num(v):
    if isinstance(v, bool) or not isinstance(v, (int, float)) or v != v or v in (float("inf"), float("-inf")):
        return None
    return v


def _diff(t, a, b):
    x, y = _num(t.get(a)), _num(t.get(b))
    if x is None or y is None or y < x:  # a missing, non-numeric or backwards timing is treated as not measured
        return None
    return (y - x) / 1e6


def durations_ms(job: dict) -> dict:
    t = job.get("timings")
    t = t if isinstance(t, dict) else {}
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


def queue_context(jobs: list) -> dict:
    """jobId -> "empty" | "back_to_back" for shutter-to-shutter (spec 9). A shot is back-to-back when it was taken before
    the previous shot (by shutterNs, any path) was saved; unclassified when the previous shot never saved."""
    shots = sorted((j for j in jobs if _num((j.get("timings") or {}).get("shutterNs")) is not None),
                   key=lambda j: j["timings"]["shutterNs"])
    out = {}
    for prev, cur in zip(shots, shots[1:]):
        saved = _num(prev["timings"].get("savedNs"))
        if saved is None:
            continue
        out[cur.get("jobId")] = "back_to_back" if cur["timings"]["shutterNs"] < saved else "empty"
    return out


def is_uncalibrated(calibration) -> bool:
    """The record's calibration says the photo was processed uncalibrated: "none", or a refused store
    ("refused: <msg>; processed uncalibrated"). Same rule as the app's CameraUiLogic.isUncalibrated."""
    return isinstance(calibration, str) and (calibration == "none" or calibration.startswith("refused"))


def summarise(jobs: list, hot_path: str, context=None) -> dict:
    """Medians and p90 cover terminal DONE records only. Failed and non-terminal records are counted separately;
    peak RSS is the maximum over every record that has one (a failed job may hold the highest value)."""
    context = context or {}
    done = [j for j in jobs if j.get("state") == "done"]
    failed = [j for j in jobs if j.get("state") == "failed"]
    nonterm = [j for j in jobs if j.get("state") not in ("done", "failed")]
    per = [durations_ms(j) for j in done]
    median, p90, n = {}, {}, {}
    for k in DURATIONS:
        vals = [d[k] for d in per if d[k] is not None]
        n[k], median[k], p90[k] = len(vals), (statistics.median(vals) if vals else None), (_percentile(vals, 0.9) if vals else None)
    for cls in ("empty", "back_to_back"):
        vals = [d["shutter_to_shutter"] for j, d in zip(done, per)
                if d["shutter_to_shutter"] is not None and context.get(j.get("jobId")) == cls]
        key = "shutter_to_shutter_" + cls
        n[key], median[key], p90[key] = len(vals), (statistics.median(vals) if vals else None), (_percentile(vals, 0.9) if vals else None)
    fps = [_num(j.get("ringFps")) for j in done]
    fps = [v for v in fps if v is not None]
    rss = [v for v in (_num(j.get("peakRssBytes")) for j in jobs) if v is not None]
    n["ring_fps"], n["peak_rss"] = len(fps), len(rss)
    return {
        "hot_path": hot_path, "count": len(done), "median": median, "p90": p90, "n": n,
        "ring_fps_median": statistics.median(fps) if fps else None,
        "peak_rss_max": max(rss) if rss else None,
        "ultra_hdr_count": sum(1 for j in done if j.get("ultraHdr") is True),
        "non_ultra_hdr_count": sum(1 for j in done if j.get("ultraHdr") is False),
        "uncalibrated_count": sum(1 for j in done if is_uncalibrated(j.get("calibration"))),
        "failed_count": len(failed),
        "nonTerminal": len(nonterm), "nonTerminalJobs": [(j.get("jobId"), j.get("state")) for j in nonterm],
        "retriedJobs": [j.get("jobId") for j in jobs if isinstance(j.get("attempts"), int) and j["attempts"] > 1],
    }


def hot_path_verdict(memory_ms: list, folder_ms: list) -> tuple:
    short = [f"{name} ({len(v)})" for name, v in (("memory", memory_ms), ("folder", folder_ms)) if len(v) < D10_MIN_SHOTS]
    if short:
        return "inconclusive", f"fewer than {D10_MIN_SHOTS} shots on {', '.join(short)}; default unchanged"
    t_mem, t_folder = statistics.median(memory_ms), statistics.median(folder_ms)
    diff = t_folder - t_mem
    head = f"T_mem = {t_mem:g} ms, T_folder = {t_folder:g} ms, T_folder - T_mem = {diff:g} ms. Rule: "
    if t_folder <= D10_FOLDER_MAX_MS and diff <= D10_FOLDER_EXTRA_MAX_MS:
        return "folder", head + (f"the burst folder stays the default because T_folder <= {D10_FOLDER_MAX_MS} ms and "
                                 f"T_folder - T_mem <= {D10_FOLDER_EXTRA_MAX_MS} ms.")
    return "memory", head + (f"the burst folder stays the default only if T_folder <= {D10_FOLDER_MAX_MS} ms and "
                             f"T_folder - T_mem <= {D10_FOLDER_EXTRA_MAX_MS} ms; otherwise in-memory is the default and "
                             f"the burst folder is written only with Keep input burst.")


MIN_BUDGET_SHOTS = 5


def budget_verdicts(summary_by_path: dict, default_path: str) -> list:
    """Umbrella budgets for the default path only. Statistics as in spec 9: p90 of shutter-to-saved, median of
    shutter-to-shutter (empty queue, and back-to-back), median ringFps, maximum peak RSS."""
    s = summary_by_path.get(default_path)
    out = []

    def judge(label, value, n, limit, unit, upper=True):
        if s is None or value is None:
            return label, "not measured"
        if n < MIN_BUDGET_SHOTS:
            return label, f"not measured (n<{MIN_BUDGET_SHOTS})"
        if (value < limit) if upper else (value >= limit):
            return label, "met"
        return label, f"missed by {abs(value - limit):g} {unit}"

    g = (lambda d, k: s[d][k]) if s else (lambda d, k: None)
    nn = (lambda k: s["n"][k]) if s else (lambda k: 0)
    out.append(judge("HDR result p90 under 4000 ms", g("p90", "shutter_to_saved"), nn("shutter_to_saved"), 4000, "ms"))
    out.append(judge("Shutter-to-shutter median under 1000 ms (empty queue)", g("median", "shutter_to_shutter_empty"),
                     nn("shutter_to_shutter_empty"), 1000, "ms"))
    out.append(judge("Shutter-to-shutter median under 1000 ms (back-to-back)", g("median", "shutter_to_shutter_back_to_back"),
                     nn("shutter_to_shutter_back_to_back"), 1000, "ms"))
    out.append(judge("Viewfinder ringFps median at least 29.5", s["ring_fps_median"] if s else None, nn("ring_fps"), 29.5, "fps",
                     upper=False))
    out.append(judge("Peak RSS maximum under 1.5e9 bytes", s["peak_rss_max"] if s else None, nn("peak_rss"), 1.5e9, "bytes"))
    return out


def _f(v):
    return "-" if v is None else f"{v:.0f}"


def render(jobs_dir: Path, summary_by_path: dict, verdict: tuple, notes, jobs=None, skipped=(), default_path="memory") -> str:
    jobs = jobs or []
    L = ["# M3 HDR timing report", "", f"Jobs folder: `{jobs_dir}`", ""]
    L += ["## Device and build", ""]
    with_report = [j for j in jobs if isinstance(j.get("pipelineReport"), dict) and j["pipelineReport"].get("burst")]
    newest = max(with_report, key=lambda j: j.get("createdAtMs", 0), default=None)
    if newest:
        L += [f"- from job {newest.get('jobId')} (newest record with a report)"]
        L += [f"- {k}: {v}" for k, v in newest["pipelineReport"]["burst"].items()]
    else:
        L += ["- no record has pipelineReport.burst"]
    L += ["", "## Per path summary", "",
          "Medians and 90th percentiles cover terminal DONE records only (failed and non-terminal records are listed below).", ""]
    for path, s in summary_by_path.items():
        mark = " (default path)" if path == default_path else ""
        L += [f"### {path}{mark}: {s['count']} done shots", "", "| path | duration | median ms | p90 ms | n |", "|---|---|---|---|---|"]
        for k in list(DURATIONS) + ["shutter_to_shutter_empty", "shutter_to_shutter_back_to_back"]:
            L.append(f"| {path} | {k} | {_f(s['median'][k])} | {_f(s['p90'][k])} | {s['n'][k]} |")
        L += [""]
    L += ["## Budgets", "", f"Umbrella budgets apply to the default path only (`{default_path}`). Other paths are measurements, "
          "shown in the tables above.", "", "| budget | result |", "|---|---|"]
    L += [f"| {b} | {r} |" for b, r in budget_verdicts(summary_by_path, default_path)]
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
    L += [f"- nonTerminal records (not in any median): {sum(s['nonTerminal'] for s in summary_by_path.values())}"]
    for path, s in summary_by_path.items():
        L += [f"  - {path}: {jid} is {st}" for jid, st in s["nonTerminalJobs"]]
    retried = [(path, jid) for path, s in summary_by_path.items() for jid in s["retriedJobs"]]
    L += [f"- retried (attempts > 1): {path} {jid}" for path, jid in retried]
    L += [f"- skipped files: {m}" for m in skipped]
    if counts:
        L += ["", "| message | count |", "|---|---|"] + [f"| {m} | {n} |" for m, n in sorted(counts.items())]
    L += ["", "## Notes", "", notes or "(none)", ""]
    return "\n".join(L)

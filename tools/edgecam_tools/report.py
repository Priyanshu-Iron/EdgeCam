"""M0 report rendering from device_profile.json (spec sections 6, 10, 11). Renders the profile it is given; the caller
(m0_report.py) merges profile_overrides.json into it first, since the pulled profile holds only the phone's verdicts."""

FALLBACKS = {
    "longExposure": "Astro stacks frames at the longest advertised exposure; the noise cost against 16 to 20 s frames is measured in M6.",
    "fullResRaw": "Super-res relies on the multi-frame merge alone.",
    "inSensorHdr": "HDR uses bracketing only.",
    "ois": "Handheld Night uses shorter frames than the 1/4 s target, set from the measured blur.",
    "rawIsClean": "The noise model is fitted to what is measured, and the merge is tuned for correlated noise.",
    "temperatureAccess": "Heat-aware capture uses battery temperature and thermal status, plus dark-frame drift.",
    "halHotPixelCorrection": "Hot pixels are handled only by the app's calibration map.",
    "burstRate": "ZSL and burst sizes are set from the measured frame rate.",
    "fullResRawDetail": "The full-resolution stream adds no detail; super-res relies on the multi-frame merge alone.",
    "clockCheck": "Gyro samples are aligned to frames by correlation, not by timestamp.",
}

LABELS = {
    "longExposure": "Long exposure",
    "fullResRaw": "Full-resolution RAW",
    "fullResRawDetail": "Full-resolution RAW detail",
    "inSensorHdr": "In-sensor HDR",
    "burstRate": "RAW burst rate",
    "rawIsClean": "RAW is unprocessed",
    "halHotPixelCorrection": "HAL hot pixel correction",
    "ois": "OIS",
    "temperatureAccess": "Temperature access",
    "clockCheck": "Sensor and gyro clock",
}

EXPOSURE_KEYS = ("android.sensor.info.exposureTimeRange", "com.lenovo.moto.sensor.info.exposureTimeRange")
ISO_KEY = "android.sensor.info.sensitivityRange"
PIXEL_KEY = "android.sensor.info.pixelArraySize"
DETAIL_NOTE = "Full-resolution RAW is not available to this app; the detail check was not run."


def _tests(profile, camera_id):
    return profile["cameras"][camera_id].get("tests", {})


def _seconds(ns) -> str:
    return f"{ns / 1e9:.2f} s"


def _advertised_exposure_ns(adv):
    uppers = [adv[k][1] for k in EXPOSURE_KEYS if isinstance(adv.get(k), list) and len(adv[k]) == 2]
    return max(uppers) if uppers else None


def _best_fps(evidence):
    fps = [v["fps"] for v in evidence.values() if isinstance(v, dict) and isinstance(v.get("fps"), (int, float))]
    return max(fps) if fps else None


def _advertised(name, adv) -> str:
    if name == "longExposure":
        ns = _advertised_exposure_ns(adv)
        return _seconds(ns) if ns is not None else "not advertised"
    if name in ("fullResRaw", "fullResRawDetail"):
        size = adv.get(PIXEL_KEY)
        return f"{size[0]}x{size[1]} pixel array" if isinstance(size, list) and len(size) == 2 else "not advertised"
    if name == "rawIsClean":
        iso = adv.get(ISO_KEY)
        return f"ISO {iso[0]} to {iso[1]}" if isinstance(iso, list) and len(iso) == 2 else "not advertised"
    return "n/a"


def _measured(name, result) -> str:
    ev = result.get("evidence") or {}
    if name == "longExposure" and ev.get("maxWorkingExposureNs") is not None:
        return _seconds(ev["maxWorkingExposureNs"])
    if name == "burstRate":
        fps = _best_fps(ev)
        if fps is not None:
            return f"{fps:.1f} fps"
    if name == "fullResRaw" and ev.get("candidateSize"):
        return f"{ev['candidateSize']} ({ev.get('workingAttempt') or 'no working attempt'})"
    return result.get("reason") or "-"


def _consequence(name, result) -> str:
    verdict = result["verdict"]
    if verdict == "does_not_work":
        return FALLBACKS.get(name, "No fallback defined.")
    if verdict == "inconclusive":
        return "Not determined."
    return "None."


def _cell(text) -> str:
    return str(text).replace("|", "/").replace("\n", " ")


def camera_table(profile: dict, camera_id: str) -> str:
    adv = profile["cameras"][camera_id].get("advertised", {})
    lines = ["| Capability | Advertised | Measured | Verdict | Consequence |", "|---|---|---|---|---|"]
    for name, result in _tests(profile, camera_id).items():
        suffix = " (PC)" if result.get("source") == "pc" else ""
        row = [LABELS.get(name, name), _advertised(name, adv), _measured(name, result),
               result["verdict"] + suffix, _consequence(name, result)]
        lines.append("| " + " | ".join(_cell(c) for c in row) + " |")
    return "\n".join(lines)


def cannot_do(profile: dict, camera_id: str) -> list:
    return [f"- Camera {camera_id}, {LABELS.get(n, n)} (`{n}`): {FALLBACKS.get(n, 'No fallback defined.')}"
            for n, r in _tests(profile, camera_id).items() if r["verdict"] == "does_not_work"]


def not_determined(profile: dict, camera_id: str) -> list:
    return [f"- Camera {camera_id}, {LABELS.get(n, n)} (`{n}`): {r.get('reason') or 'no reason recorded'}"
            for n, r in _tests(profile, camera_id).items() if r["verdict"] == "inconclusive"]


def _exposure_text(seconds) -> str:
    if seconds is None:
        return "-"
    if 0 < seconds < 1:
        return f"1/{round(1 / seconds)} s"
    return f"{seconds:g} s"


def _stock_section(stock) -> list:
    if not stock:
        return ["No stock photos were supplied."]
    out = [f"ISO {stock.get('iso_min')} to {stock.get('iso_max')}; exposure "
           f"{stock.get('exposure_min_s')} s to {stock.get('exposure_max_s')} s.",
           "Within the review range (ISO 10,000 to 18,000, 1/25 to 1/17 s): "
           + ("yes" if stock.get("within_review_range") else "no") + "."]
    photos = stock.get("photos") or []
    if photos:
        out += ["", "| File | ISO | Exposure |", "|---|---|---|"]
        for r in photos:
            if "error" in r:
                out.append(f"| {_cell(r['file'])} | unreadable | {_cell(r['error'])} |")
            else:
                iso = r.get("iso")
                out.append(f"| {_cell(r['file'])} | {'-' if iso is None else iso} | {_exposure_text(r.get('exposure_s'))} |")
    return out


def _cross_section(isp) -> list:
    if not isp:
        return ["No ISP cross-check file was supplied."]
    out = []
    for camera_id, entry in isp.items():
        bad = entry.get("mismatches", [])
        out.append(f"- Camera {camera_id}: " + ("PC recomputation agrees with the phone." if not bad
                                                  else f"{len(bad)} mismatches between phone and PC."))
        out += [f"  - {m}" for m in bad]
    return out


def render(profile: dict, roles: dict, stock, isp_crosscheck) -> str:
    cameras = list(profile["cameras"])
    undetermined = [line for c in cameras for line in not_determined(profile, c)]
    cannot = [line for c in cameras for line in cannot_do(profile, c)]
    out = ["# M0 report", ""]
    if undetermined:
        out += [f"M0 is incomplete: {len(undetermined)} tests have no verdict.", ""]
    out += ["## Device", "",
            f"- Model: {profile.get('model')}", f"- Build: {profile.get('buildFingerprint')}",
            f"- API level: {profile.get('apiLevel')}", f"- App version: {profile.get('appVersion')}",
            f"- Profile generated: {profile.get('generatedAt')}", ""]
    for c in cameras:
        out += [f"## Camera {c} ({roles.get(c, 'unknown role')})", ""]
        if not _tests(profile, c):
            out += ["Not probed.", ""]
            continue
        out += [camera_table(profile, c), ""]
        full = _tests(profile, c).get("fullResRaw")
        if full is not None and full["verdict"] != "works":
            out += [DETAIL_NOTE, ""]
    out += ["## Stock camera baseline", ""] + _stock_section(stock) + [""]
    out += ["## Cross-check", ""] + _cross_section(isp_crosscheck) + [""]
    out += ["## What this phone cannot do", ""] + (cannot or ["Nothing recorded as not working."]) + [""]
    out += ["## Not determined", ""] + (undetermined or ["All tests have a verdict."]) + [""]
    return "\n".join(out)

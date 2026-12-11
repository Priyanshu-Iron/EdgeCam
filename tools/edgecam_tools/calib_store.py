"""EdgeCam calibration store: writer, reader and validator (schema version 1).

Layout and rules are in docs/superpowers/specs/2026-12-11-m1-calibration-design.md section 6.
"""
import json
import math
import struct
from pathlib import Path

import numpy as np

SCHEMA_VERSION = 1
HOT_PIXEL_DTYPE = np.dtype([("x", "<u2"), ("y", "<u2"), ("offsetDn100", "<f4"), ("rateDnPerS100", "<f4")])

CFA_PATTERNS = ("RGGB", "GRBG", "GBRG", "BGGR")
STATUSES = ("measured", "skipped", "inconclusive")
FIT_QUALITIES = ("good", "fair", "poor")
VERDICTS = ("works", "does_not_work", "inconclusive")

HOTPIXELS_FILE = "hotpixels.bin"
SHADING_FILE = "shading_gain.bin"
JSON_FILE = "calibration.json"


class StoreError(Exception):
    pass


def is_bare_file_name(name):
    """Spec 6.2: a `file` value names a file in the camera folder: no separator, not absolute, not . or .."""
    return (isinstance(name, str) and name not in ("", ".", "..") and "/" not in name and "\\" not in name
            and not Path(name).is_absolute())


def write_store(camera_dir, doc, hot_pixels, shading_gains):
    camera_dir = Path(camera_dir)
    camera_dir.mkdir(parents=True, exist_ok=True)
    hp_bytes = None
    if hot_pixels is None:
        doc["hotPixels"]["file"] = None
        doc["hotPixels"]["count"] = 0
    else:
        hp = np.asarray(hot_pixels).astype(HOT_PIXEL_DTYPE)
        hp = hp[np.lexsort((hp["x"], hp["y"]))]
        doc["hotPixels"]["file"] = HOTPIXELS_FILE
        doc["hotPixels"]["count"] = int(hp.shape[0])
        hp_bytes = b"ECHP" + struct.pack("<II", 1, hp.shape[0]) + hp.tobytes()
    sg_bytes = None
    if shading_gains is None:
        doc["shading"]["file"] = None
        doc["shading"]["gridWidth"] = 0
        doc["shading"]["gridHeight"] = 0
    else:
        g = np.asarray(shading_gains, dtype="<f4")
        if g.ndim != 3 or g.shape[2] != 4:
            raise StoreError("shading_gains must have shape (gridHeight, gridWidth, 4)")
        gh, gw = g.shape[0], g.shape[1]
        doc["shading"]["file"] = SHADING_FILE
        doc["shading"]["gridWidth"] = int(gw)
        doc["shading"]["gridHeight"] = int(gh)
        sg_bytes = b"ECSG" + struct.pack("<III", 1, gw, gh) + np.ascontiguousarray(g).tobytes()
    (camera_dir / JSON_FILE).write_text(json.dumps(doc, indent=2), encoding="utf-8")
    for name, data in ((HOTPIXELS_FILE, hp_bytes), (SHADING_FILE, sg_bytes)):
        p = camera_dir / name
        if data is None:
            if p.exists():
                p.unlink()
        else:
            p.write_bytes(data)


def read_store(camera_dir):
    camera_dir = Path(camera_dir)
    probs = validate(camera_dir)
    if probs:
        raise StoreError("; ".join(probs))
    doc = json.loads((camera_dir / JSON_FILE).read_text(encoding="utf-8"))
    hot = None
    if doc["hotPixels"]["status"] == "measured":
        data = (camera_dir / doc["hotPixels"]["file"]).read_bytes()
        hot = np.frombuffer(data, dtype=HOT_PIXEL_DTYPE, offset=12).copy()
    gains = None
    if doc["shading"]["status"] == "measured":
        data = (camera_dir / doc["shading"]["file"]).read_bytes()
        gw, gh = doc["shading"]["gridWidth"], doc["shading"]["gridHeight"]
        gains = np.frombuffer(data, dtype="<f4", offset=16).reshape(gh, gw, 4).copy()
    return doc, hot, gains


# ---------------------------------------------------------------- validation

def _is_int(v):
    return isinstance(v, int) and not isinstance(v, bool)


def _is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def _is_str(v):
    return isinstance(v, str)


def _num_array(v, n):
    return isinstance(v, list) and len(v) == n and all(_is_num(x) for x in v)


def _get(doc, path, probs, check, what):
    """Fetch a required key by dotted path and check its type. Returns (found, value)."""
    cur = doc
    for part in path.split("."):
        if not isinstance(cur, dict) or part not in cur:
            if getattr(check, "nullable", False):
                return True, None  # an absent nullable key reads as null
            probs.append(f"{path} is missing")
            return False, None
        cur = cur[part]
    if not check(cur):
        probs.append(f"{path} must be {what}")
        return False, None
    return True, cur


def _nullable(check):
    def fn(v):
        return v is None or check(v)
    fn.nullable = True
    return fn


def validate(camera_dir):
    camera_dir = Path(camera_dir)
    path = camera_dir / JSON_FILE
    if not path.is_file():
        return [f"{JSON_FILE} does not exist in {camera_dir}"]
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (ValueError, OSError) as e:
        return [f"{JSON_FILE} does not parse: {e}"]
    if not isinstance(doc, dict):
        return [f"{JSON_FILE} must contain a JSON object"]
    ok, ver = _get(doc, "schemaVersion", [], _is_int, "an int")
    if not ok:
        return ["schemaVersion is missing or not an int"]
    if ver != SCHEMA_VERSION:
        return [f"schemaVersion {ver} is not supported (expected {SCHEMA_VERSION})"]

    probs = []
    for key in ("cameraId", "createdAt", "toolVersion", "source", "device.model",
                "device.buildFingerprint", "channelOrder", "noise.model"):
        _get(doc, key, probs, _is_str, "a string")
    _get(doc, "runIds", probs, lambda v: isinstance(v, list) and all(_is_str(x) for x in v), "a list of strings")
    _get(doc, "sensor.width", probs, _is_int, "an int")
    _get(doc, "sensor.height", probs, _is_int, "an int")
    _get(doc, "sensor.whiteLevel", probs, _is_int, "an int")
    ok, cfa = _get(doc, "sensor.cfa", probs, _is_str, "a string")
    if ok and cfa not in CFA_PATTERNS:
        probs.append(f"sensor.cfa {cfa!r} is not one of {', '.join(CFA_PATTERNS)}")
    _get(doc, "sensor.blackLevel", probs, lambda v: _num_array(v, 4), "an array of 4 numbers")

    _validate_noise(doc, probs)

    for key in ("hotPixels", "shading"):
        ok, st = _get(doc, f"{key}.status", probs, _is_str, "a string")
        if ok and st not in STATUSES:
            probs.append(f"{key}.status {st!r} is not one of {', '.join(STATUSES)}")
        _get(doc, f"{key}.reason", probs, _nullable(_is_str), "a string or null")
        ok, name = _get(doc, f"{key}.file", probs, _nullable(_is_str), "a string or null")
        if ok and name is not None and not is_bare_file_name(name):
            probs.append(f"{key}.file {name!r} must be a bare file name (no path separator, not absolute, not . or ..)")
    _get(doc, "hotPixels.count", probs, _is_int, "an int")
    _get(doc, "hotPixels.detectionSigma", probs, _is_num, "a number")
    _get(doc, "hotPixels.isos", probs, lambda v: isinstance(v, list) and all(_is_int(x) for x in v), "a list of ints")
    _get(doc, "hotPixels.maxExposureNs", probs, _is_int, "an int")
    _get(doc, "shading.rawShadingApplied", probs, _nullable(lambda v: isinstance(v, bool)), "a bool or null")
    _get(doc, "shading.rawCornerToCentre", probs, _nullable(lambda v: _num_array(v, 4)), "null or an array of 4 numbers")
    _get(doc, "shading.halMapCornerToCentre", probs, _nullable(lambda v: _num_array(v, 4)), "null or an array of 4 numbers")
    _get(doc, "shading.iso", probs, _nullable(_is_int), "an int or null")
    _get(doc, "shading.gridWidth", probs, _is_int, "an int")
    _get(doc, "shading.gridHeight", probs, _is_int, "an int")

    ok, vd = _get(doc, "halHotPixelCorrection.verdict", probs, _is_str, "a string")
    if ok and vd not in VERDICTS:
        probs.append(f"halHotPixelCorrection.verdict {vd!r} is not one of {', '.join(VERDICTS)}")
    _get(doc, "halHotPixelCorrection.reason", probs, _nullable(_is_str), "a string or null")
    _get(doc, "halHotPixelCorrection.offCount", probs, _is_int, "an int")
    _get(doc, "halHotPixelCorrection.onCount", probs, _is_int, "an int")
    _get(doc, "colour.status", probs, _is_str, "a string")
    _get(doc, "colour.reason", probs, _is_str, "a string")
    _get(doc, "skipped", probs,
         lambda v: isinstance(v, list) and all(
             isinstance(x, dict) and _is_str(x.get("item")) and _is_str(x.get("reason")) for x in v),
         "a list of {item, reason} objects")

    if not probs:
        if doc["hotPixels"]["status"] == "measured":
            _validate_hotpixels(camera_dir, doc, probs)
        if doc["shading"]["status"] == "measured":
            _validate_shading(camera_dir, doc, probs)
    return probs


def _validate_noise(doc, probs):
    ok, isos = _get(doc, "noise.isos", probs, lambda v: isinstance(v, list), "a list")
    if ok:
        if not isos:
            probs.append("noise.isos must not be empty")
        last = None
        for i, e in enumerate(isos):
            p = f"noise.isos[{i}]"
            if not isinstance(e, dict):
                probs.append(f"{p} must be an object")
                continue
            ok_iso, iso = _get(e, "iso", [], _is_int, "")
            if not ok_iso:
                probs.append(f"{p}.iso is missing or not an int")
            else:
                if last is not None and iso <= last:
                    probs.append(f"noise.isos must be ascending and unique ({p}.iso {iso} follows {last})")
                last = iso
            for k in ("a", "b"):
                if k not in e or not _num_array(e[k], 4):
                    probs.append(f"{p}.{k} must be an array of 4 numbers")
                elif any(x < 0 for x in e[k]):
                    probs.append(f"{p}.{k} must be >= 0")
            if not _is_int(e.get("exposureNs")):
                probs.append(f"{p}.exposureNs must be an int")
            if not _num_array(e.get("signalRangeDn"), 2):
                probs.append(f"{p}.signalRangeDn must be an array of 2 numbers")
            if not _is_int(e.get("points")):
                probs.append(f"{p}.points must be an int")
            if not _is_num(e.get("fitRmsRelative")):
                probs.append(f"{p}.fitRmsRelative must be a number")
            if e.get("fitQuality") not in FIT_QUALITIES:
                probs.append(f"{p}.fitQuality must be one of {', '.join(FIT_QUALITIES)}")
            if not _is_num(e.get("spatialCorrelationFactor")):
                probs.append(f"{p}.spatialCorrelationFactor must be a number")
            if not _num_array(e.get("noiseShape"), 8):
                probs.append(f"{p}.noiseShape must be an array of 8 numbers")
            if not (e.get("halRatio") is None or _is_num(e["halRatio"])):
                probs.append(f"{p}.halRatio must be a number or null")
    ok, dc = _get(doc, "noise.darkCurrent", probs, lambda v: isinstance(v, list), "a list")
    if ok:
        last = None
        for i, e in enumerate(dc):
            p = f"noise.darkCurrent[{i}]"
            if not isinstance(e, dict):
                probs.append(f"{p} must be an object")
                continue
            if not _is_int(e.get("iso")):
                probs.append(f"{p}.iso must be an int")
            else:
                if last is not None and e["iso"] < last:
                    probs.append(f"noise.darkCurrent must be sorted by iso ({p})")
                last = e["iso"]
            ex = e.get("exposuresNs")
            n = None
            if not (isinstance(ex, list) and all(_is_int(x) for x in ex)):
                probs.append(f"{p}.exposuresNs must be a list of ints")
            elif len(ex) < 2:
                probs.append(f"{p}.exposuresNs needs at least 2 entries")
            elif any(b <= a for a, b in zip(ex, ex[1:])):
                probs.append(f"{p}.exposuresNs must be ascending")
            else:
                n = len(ex)
            for k in ("varianceDn2", "meanOffsetDn"):
                v = e.get(k)
                if not (isinstance(v, list) and all(_num_array(r, 4) for r in v)):
                    probs.append(f"{p}.{k} must be a list of arrays of 4 numbers")
                elif n is not None and len(v) != n:
                    probs.append(f"{p}.{k} length {len(v)} does not match exposuresNs length {n}")


def _validate_hotpixels(camera_dir, doc, probs):
    hp = doc["hotPixels"]
    if hp.get("file") is None:
        probs.append("hotPixels.file is null but hotPixels.status is measured")
        return
    name = hp.get("file")
    if not is_bare_file_name(name):
        return  # reported by validate
    f = camera_dir / name
    if not f.is_file():
        probs.append(f"{name} is missing (hotPixels.status is measured)")
        return
    data = f.read_bytes()
    if len(data) < 12:
        probs.append(f"{name} is shorter than its 12 byte header")
        return
    if data[:4] != b"ECHP":
        probs.append(f"{name} has wrong magic {data[:4]!r} (expected ECHP)")
        return
    version, count = struct.unpack_from("<II", data, 4)
    if version != 1:
        probs.append(f"{name} has format version {version} (expected 1)")
        return
    if len(data) != 12 + 12 * count:
        probs.append(f"{name} size {len(data)} does not match 12 + 12 * count ({12 + 12 * count})")
        return
    if count != hp["count"]:
        probs.append(f"hotPixels.count {hp['count']} does not match the {count} records in {name}")
    rec = np.frombuffer(data, dtype=HOT_PIXEL_DTYPE, offset=12)
    w, h = doc["sensor"]["width"], doc["sensor"]["height"]
    if count and (np.any(rec["x"] >= w) or np.any(rec["y"] >= h)):
        probs.append(f"{name} has a record outside the {w}x{h} sensor")
    if count > 1:
        key = rec["y"].astype(np.int64) * 65536 + rec["x"].astype(np.int64)
        d = np.diff(key)
        if np.any(d == 0):
            probs.append(f"{name} has duplicate records")
        if np.any(d < 0):
            probs.append(f"{name} records are not sorted by (y, x)")
    if count and not (np.all(np.isfinite(rec["offsetDn100"])) and np.all(np.isfinite(rec["rateDnPerS100"]))):
        probs.append(f"{name} has a non-finite offset or rate")


def _validate_shading(camera_dir, doc, probs):
    sh = doc["shading"]
    if sh.get("file") is None:
        probs.append("shading.file is null but shading.status is measured")
        return
    name = sh.get("file")
    if not is_bare_file_name(name):
        return  # reported by validate
    f = camera_dir / name
    if not f.is_file():
        probs.append(f"{name} is missing (shading.status is measured)")
        return
    data = f.read_bytes()
    if len(data) < 16:
        probs.append(f"{name} is shorter than its 16 byte header")
        return
    if data[:4] != b"ECSG":
        probs.append(f"{name} has wrong magic {data[:4]!r} (expected ECSG)")
        return
    version, gw, gh = struct.unpack_from("<III", data, 4)
    if version != 1:
        probs.append(f"{name} has format version {version} (expected 1)")
        return
    if gw != sh["gridWidth"] or gh != sh["gridHeight"]:
        probs.append(f"{name} grid {gw}x{gh} does not match shading.gridWidth x gridHeight "
                     f"{sh['gridWidth']}x{sh['gridHeight']}")
        return
    if gw < 2 or gh < 2:
        probs.append(f"shading grid {gw}x{gh} must be at least 2x2")
        return
    if len(data) != 16 + 16 * gw * gh:
        probs.append(f"{name} size {len(data)} does not match 16 + 16 * w * h ({16 + 16 * gw * gh})")
        return
    g = np.frombuffer(data, dtype="<f4", offset=16)
    if not np.all(np.isfinite(g)) or np.any(g <= 0):
        probs.append(f"{name} has a gain that is not finite and > 0")

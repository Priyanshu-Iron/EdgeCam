"""The tuned parameters file (M7 spec 5.2). TunedParams.kt applies the same rules with the same messages."""
import copy
import hashlib
import json
import math
from pathlib import Path

SCHEMA_VERSION = 1
_COMMON = {"merge.temporalStrength", "merge.spatialStrength", "finish.sharpenAmount", "finish.sharpenSigma"}
ALLOWED = {"hdr": _COMMON, "night": _COMMON | {"finish.shadingStrength"}}
RANGES = {"merge.temporalStrength": (4.0, 16.0), "merge.spatialStrength": (0.5, 2.0), "finish.sharpenAmount": (0.1, 0.45),
          "finish.sharpenSigma": (0.8, 1.4), "finish.shadingStrength": (0.6, 1.0)}


class TunedParamsError(ValueError):
    pass


def empty() -> dict:
    return {"schemaVersion": SCHEMA_VERSION, "version": 0, "createdAt": None, "rule": None, "pipelineVersion": None, "inputsSha256": None,
            "tuningBursts": [], "heldOutBursts": [], "heldOut": {}, "modes": {}}


def _object(value, name: str) -> dict:
    if not isinstance(value, dict):
        raise TunedParamsError(f"{name} is not an object")
    return value


def _is_int(v) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def flatten(mode_params: dict) -> dict:
    """{"merge": {"temporalStrength": 8}} -> {"merge.temporalStrength": 8}"""
    return {f"{group}.{key}": v for group, values in mode_params.items() for key, v in _object(values, group).items()}


def nest(flat: dict) -> dict:
    out = {}
    for name, v in flat.items():
        group, key = name.split(".")
        out.setdefault(group, {})[key] = v
    return out


def validate(doc: dict) -> None:
    doc = _object(doc, "tuned params")
    if not _is_int(doc.get("schemaVersion")) or doc["schemaVersion"] != SCHEMA_VERSION:
        raise TunedParamsError(f"unsupported schemaVersion {doc.get('schemaVersion')}")
    if not _is_int(doc.get("version")) or doc["version"] < 0:
        raise TunedParamsError("version is not a non-negative integer")
    for mode, params in _object(doc.get("modes"), "modes").items():
        if mode not in ALLOWED:
            raise TunedParamsError(f"unknown mode {mode}")
        for key, v in flatten(_object(params, mode)).items():
            if key not in RANGES:
                raise TunedParamsError(f"key {key} not tunable")
            if key not in ALLOWED[mode]:
                raise TunedParamsError(f"{key} not tunable in {mode}")
            if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
                raise TunedParamsError(f"{key} is not a finite number")
            low, high = RANGES[key]
            if not low <= v <= high:
                raise TunedParamsError(f"{key} {float(v)} outside {low}..{high}")


def load(path: Path) -> dict:
    try:
        doc = json.loads(Path(path).read_text(encoding="utf-8"))
    except ValueError:
        raise TunedParamsError("not valid JSON") from None
    validate(doc)
    return doc


def overlay(doc: dict, mode: str, params: dict) -> dict:
    """The mode's parameters with the tuned values set; a new object, everything else as it was."""
    out = copy.deepcopy(params)
    for group, values in doc["modes"].get(mode, {}).items():
        out[group] = {**out.get(group, {}), **values}
    return out


def sha256(path: Path) -> str:
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write(path: Path, doc: dict) -> None:
    validate(doc)
    Path(path).write_text(json.dumps(doc, indent=2, sort_keys=True, allow_nan=False) + "\n", encoding="utf-8")

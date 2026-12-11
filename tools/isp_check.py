"""isp_check.py <profile.json> <bursts root>

Recomputes the rawIsClean measurements (spec 4.5) from the bursts named in the evidence, writes isp_crosscheck.json
beside the profile, and exits 1 if a value differs from the phone's by more than 2% (absolute difference under 0.005
is accepted for correlations and shares). Mirrors IspProcessingTest / DarkFlatMeasurements on the phone.
"""
import json
import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst, stats  # noqa: E402

PATCH = 512
REL_TOL = 0.02
ABS_TOL = 0.005
ABS_TOLERANT = {"corrH", "corrV", "emptyBinShare"}


def _black_levels(entry: dict) -> list:
    dynamic = entry.get("dynamicBlackLevel")
    if dynamic and len(dynamic) == 4:
        return [float(v) for v in dynamic]
    return [float(v) for v in entry["blackLevel"]]


def _white_level(entry: dict) -> int:
    return entry.get("dynamicWhiteLevel") or entry["whiteLevel"]


class LoadedSet:
    """A saved burst: centre patch planes per frame (delivery order) and the first frame's metadata."""

    def __init__(self, folder: Path, want_corners: bool = False):
        manifest = burst.load_manifest(folder)
        entries = [f for f in manifest["frames"] if f.get("file")]
        self.first = entries[0]
        self.black = _black_levels(self.first)
        self.white = _white_level(self.first)
        profile = self.first.get("noiseProfile") or []
        self.noise = [(profile[2 * i], profile[2 * i + 1]) for i in range(len(profile) // 2)]
        self.frames = []
        self.corners = None
        for index, entry in enumerate(entries):
            frame = burst.read_dng(folder / entry["file"])
            h, w = frame.shape
            x, y = burst.centre_origin(w, h, PATCH)
            self.frames.append(burst.planes(frame, x, y, PATCH, PATCH))
            if want_corners and index == 0:
                self.corners = corner_to_centre(frame, self.black)


def corner_to_centre(frame, black: list) -> list:
    h, w = frame.shape
    right = (w - PATCH) & ~1
    bottom = (h - PATCH) & ~1
    corners = [
        [stats.mean(p) for p in burst.planes(frame, x, y, PATCH, PATCH)]
        for x, y in ((0, 0), (right, 0), (0, bottom), (right, bottom))
    ]
    cx, cy = burst.centre_origin(w, h, PATCH)
    centre = [stats.mean(p) for p in burst.planes(frame, cx, cy, PATCH, PATCH)]
    out = []
    for plane in range(4):
        corner_signal = sum(c[plane] - black[plane] for c in corners) / 4
        out.append(corner_signal / (centre[plane] - black[plane]))
    return out


def _variance_ratio(flat: LoadedSet, plane: int):
    if plane >= len(flat.noise) or len(flat.frames) < 2:
        return None
    planes = [f[plane] for f in flat.frames]
    black = flat.black[plane]
    signal = sum(stats.mean(p) for p in planes) / len(planes) - black
    s, o = flat.noise[plane]
    predicted = stats.predicted_variance_dn(s, o, signal, flat.white - black)
    return stats.temporal_variance(planes) / predicted


def measure_iso(iso: int, dark: LoadedSet, flat: LoadedSet) -> list:
    out = []
    for plane in range(4):
        planes = [f[plane] for f in dark.frames]
        black = dark.black[plane]
        out.append({
            "iso": iso,
            "plane": plane,
            "darkSignalDn": sum(stats.mean(p) for p in planes) / len(planes) - black,
            "varianceRatio": _variance_ratio(flat, plane),
            "corrH": stats.neighbour_correlation(planes[0], planes[1], 1, 0),
            "corrV": stats.neighbour_correlation(planes[0], planes[1], 0, 1),
            "emptyBinShare": stats.empty_bin_share(planes),
            # Same definition as the phone: true when no dark frame has a value below the black level.
            "clippedBelowBlack": not any(int(p.min()) < black for p in planes),
        })
    return out


def recompute(evidence: dict, bursts_root: Path) -> dict:
    isos = []
    for m in evidence["measurements"]:
        if m["iso"] not in isos:
            isos.append(m["iso"])
    dark_folders, flat_folders = evidence["darkBursts"], evidence["flatBursts"]
    if not (len(dark_folders) == len(flat_folders) == len(isos)):
        raise ValueError("darkBursts, flatBursts and the ISOs in measurements are not the same length")
    measurements, offsets, shading = [], {}, []
    for position, iso in enumerate(isos):
        dark = LoadedSet(bursts_root / dark_folders[position])
        flat = LoadedSet(bursts_root / flat_folders[position], want_corners=position == 0)
        rows = measure_iso(iso, dark, flat)
        measurements += rows
        offsets[str(iso)] = sum(r["darkSignalDn"] for r in rows) / 4
        if position == 0:
            shading = flat.corners
    return {"measurements": measurements, "cornerToCentreRatio": shading, "blackLevelOffsetDn": offsets}


def _clean(v):
    return None if isinstance(v, float) and not math.isfinite(v) else v


def _close(name: str, phone, pc) -> bool:
    phone, pc = _clean(phone), _clean(pc)
    if phone is None or pc is None:
        return phone is None and pc is None
    if isinstance(phone, bool) or isinstance(pc, bool):
        return phone == pc
    diff = abs(phone - pc)
    if name in ABS_TOLERANT and diff < ABS_TOL:
        return True
    return diff <= REL_TOL * max(abs(phone), abs(pc))


def compare(evidence: dict, pc: dict) -> list:
    """Mismatch descriptions; empty when everything agrees. A null phone varianceRatio (flat out of range) is not compared."""
    bad = []
    phone_rows = {(m["iso"], m["plane"]): m for m in evidence["measurements"]}
    for row in pc["measurements"]:
        phone = phone_rows[(row["iso"], row["plane"])]
        for key, value in row.items():
            if key in ("iso", "plane") or (key == "varianceRatio" and phone.get(key) is None):
                continue
            if not _close(key, phone.get(key), value):
                bad.append(f"ISO {row['iso']} plane {row['plane']} {key}: phone {phone.get(key)} pc {value}")
    phone_ratio = evidence.get("cornerToCentreRatio", [])
    if len(phone_ratio) != len(pc["cornerToCentreRatio"]):
        bad.append(f"cornerToCentreRatio: phone has {len(phone_ratio)} entries, pc {len(pc['cornerToCentreRatio'])}")
    else:
        for i, (a, b) in enumerate(zip(phone_ratio, pc["cornerToCentreRatio"])):
            if not _close("cornerToCentreRatio", a, b):
                bad.append(f"cornerToCentreRatio[{i}]: phone {a} pc {b}")
    for iso, value in pc["blackLevelOffsetDn"].items():
        phone = evidence.get("blackLevelOffsetDn", {}).get(iso)
        if not _close("blackLevelOffsetDn", phone, value):
            bad.append(f"blackLevelOffsetDn[{iso}]: phone {phone} pc {value}")
    return bad


def find_evidence(profile: dict) -> list:
    """(camera id, evidence) for each camera whose rawIsClean evidence names its bursts."""
    found = []
    for camera_id, camera in profile.get("cameras", {}).items():
        evidence = camera.get("tests", {}).get("rawIsClean", {}).get("evidence", {})
        if evidence.get("measurements") and evidence.get("darkBursts"):
            found.append((camera_id, evidence))
    return found


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 2:
        print("usage: isp_check.py <profile.json> <bursts root>")
        return 2
    profile_path, root = Path(argv[0]), Path(argv[1])
    profile = json.loads(profile_path.read_text())
    found = find_evidence(profile)
    if not found:
        print("no rawIsClean evidence with burst folders in the profile")
        return 1
    report, failed = {}, False
    for camera_id, evidence in found:
        pc = recompute(evidence, root)
        mismatches = compare(evidence, pc)
        report[camera_id] = {"pc": pc, "mismatches": mismatches}
        print(f"camera {camera_id}: {'OK' if not mismatches else str(len(mismatches)) + ' mismatches'}")
        for line in mismatches:
            print(f"  FAIL {line}")
        failed |= bool(mismatches)
    (profile_path.parent / "isp_crosscheck.json").write_text(json.dumps(report, indent=2, allow_nan=False, default=_clean))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

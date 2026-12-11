"""fullres_check.py <profile.json> <bursts root>

Decides whether the full-resolution RAW frames hold real detail (spec 4.2): compares two full-resolution frames with two binned
frames of the same scene, and writes the `fullResRawDetail` result to profile_overrides.json beside the profile.
"""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import burst  # noqa: E402
from edgecam_tools.detail import detail_verdict  # noqa: E402
from edgecam_tools.overrides import write_overrides  # noqa: E402

NOT_CAPTURED = "fullResRawDetail not in profile: full-resolution RAW was not captured; detail check not run"


def find_detail(profile: dict) -> list:
    return [
        (camera_id, camera["tests"]["fullResRawDetail"]["evidence"])
        for camera_id, camera in profile.get("cameras", {}).items()
        if {"fullResBurst", "binnedBurst"} <= set(camera.get("tests", {}).get("fullResRawDetail", {}).get("evidence") or {})
    ]


def _frames(folder: Path) -> tuple:
    manifest = burst.load_manifest(folder)
    files = [f["file"] for f in manifest["frames"] if f.get("file")]
    if len(files) < 2:
        raise ValueError(f"{folder.name}: needs 2 frames, found {len(files)}")
    return burst.read_dng(folder / files[0]), burst.read_dng(folder / files[1]), manifest.get("cfa", "RGGB")


def main(argv: list) -> int:
    if len(argv) != 2:
        print("usage: fullres_check.py <profile.json> <bursts root>")
        return 2
    profile_path, root = Path(argv[0]), Path(argv[1])
    profile = json.loads(profile_path.read_text())
    found = find_detail(profile)
    if not found:
        print(NOT_CAPTURED)
        return 1
    for camera_id, evidence in found:
        full_a, full_b, cfa = _frames(root / evidence["fullResBurst"])
        binned_a, binned_b, _ = _frames(root / evidence["binnedBurst"])
        verdict, details = detail_verdict(full_a, full_b, binned_a, binned_b, cfa=cfa)
        print(f"camera {camera_id}: fullResRawDetail {verdict}; {details}")
        result = {"verdict": verdict, "evidence": details}
        if verdict == "inconclusive":
            result["reason"] = f"mosaic pattern not recognised ({details['mosaic']})"
        write_overrides(profile_path.parent / "profile_overrides.json", profile["buildFingerprint"], camera_id, {"fullResRawDetail": result})
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

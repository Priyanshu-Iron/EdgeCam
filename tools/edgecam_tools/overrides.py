"""profile_overrides.json writer; same shape as com.edgecam.core.ProfileOverrides."""
import json
from pathlib import Path


def write_overrides(path: Path, build_fingerprint: str, camera_id: str, results: dict) -> None:
    """Merge results into the file when it has the same build fingerprint; a different fingerprint replaces the file."""
    path = Path(path)
    cameras = {}
    if path.exists():
        try:
            existing = json.loads(path.read_text())
            if existing.get("buildFingerprint") == build_fingerprint:
                cameras = existing.get("cameras", {})
        except (ValueError, AttributeError):
            cameras = {}
    entry = cameras.setdefault(camera_id, {})
    for name, result in results.items():
        entry[name] = {"source": "pc", **result}
    path.write_text(json.dumps({"buildFingerprint": build_fingerprint, "cameras": cameras}, indent=2, allow_nan=False))

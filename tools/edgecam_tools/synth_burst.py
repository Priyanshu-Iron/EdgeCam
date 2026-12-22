"""Synthetic bursts for the pipeline evaluation tests (built on synth_calibration.write_burst_folder)."""
import json
from pathlib import Path

import numpy as np

from . import calib_store, synth_calibration as sc

ISO = 100
EXPOSURE_NS = 10_000_000


def _scene(width, height, mean_dn, margin, rng, flat):
    h, w = height + 2 * margin, width + 2 * margin
    if flat:
        return np.full((h, w), float(mean_dn))
    y, x = np.mgrid[0:h, 0:w].astype(np.float64)
    texture = rng.normal(size=(h // 4 + 1, w // 4 + 1))
    texture = np.kron(texture, np.ones((4, 4)))[:h, :w]
    return mean_dn * (1 + 0.3 * np.sin(x / 9.0) * np.cos(y / 7.0)) + 20.0 * texture


def write_frames(folder: Path, frames: list[np.ndarray], cfa: str = "GBRG", black: int = sc.BLACK, white: int = sc.WHITE,
                 iso: int = 1600, exposure_ns: int = 10_000_000, a: float = 0.5, b: float = 4.0, neutral=(1.0, 1.0, 1.0),
                 color_transform=None, frame_interval_ns: int = 33_333_333) -> Path:
    """Given uint16 mosaics as a burst folder. a, b: noise variance a * signal + b in DN above black, written as the HAL noise
    profile. color_transform: 9 values row by row, identity by default."""
    folder = Path(folder)
    rng_dn = white - black
    sc.write_burst_folder(folder, np.stack(frames), iso, exposure_ns, cfa, white, black, (a / rng_dn, b / (rng_dn * rng_dn)))
    doc = json.loads((folder / "burst.json").read_text())
    start = doc["frames"][0]["sensorTimestampNs"]
    for i, entry in enumerate(doc["frames"]):
        entry["sensorTimestampNs"] = start + i * frame_interval_ns
        entry["neutralPoint"] = [float(v) for v in neutral]
        if color_transform is not None:
            entry["colorTransform"] = [float(v) for v in np.asarray(color_transform).ravel()]
    (folder / "burst.json").write_text(json.dumps(doc))
    return folder


def write_synthetic_burst(folder: Path, frames: int = 8, width: int = 256, height: int = 192, shifts: list | None = None,
                          a: float = 0.5, b: float = 4.0, mean_dn: float = 200.0, seed: int = 1, flat: bool = False) -> Path:
    """GBRG burst, ISO 100, 10 ms, black 64 / white 1023, temporal noise of variance a * signal + b (signal = DN above black).
    shifts: (dx, dy) integer pixel shift of the scene per frame (default none). flat=True gives a constant scene."""
    rng = np.random.default_rng(seed)
    shifts = shifts if shifts is not None else [(0, 0)] * frames
    if len(shifts) != frames:
        raise ValueError("shifts must have one entry per frame")
    margin = max([0] + [max(abs(int(dx)), abs(int(dy))) for dx, dy in shifts])
    scene = _scene(width, height, mean_dn, margin, rng, flat)
    out = np.empty((frames, height, width), dtype=np.uint16)
    for k, (dx, dy) in enumerate(shifts):
        signal = scene[margin + int(dy):margin + int(dy) + height, margin + int(dx):margin + int(dx) + width]
        # The generator subtracts the 1/12 DN^2 that rounding adds (see synth_calibration).
        sigma = np.sqrt(np.maximum(a * signal.clip(0) + b - 1.0 / 12.0, 0.0))
        out[k] = np.clip(np.rint(sc.BLACK + signal + rng.normal(size=signal.shape) * sigma), 0, sc.WHITE)
    return write_frames(folder, list(out), iso=ISO, exposure_ns=EXPOSURE_NS, a=a, b=b)


def write_matching_calibration(camera_dir: Path, width: int = 256, height: int = 192, a: float = 0.5, b: float = 4.0,
                               iso: int = ISO) -> Path:
    """A schema-1 calibration store whose identity and noise model match write_synthetic_burst (no hot pixels, no shading)."""
    import make_calibration_fixture as fixture  # tools/ is on sys.path when the tests or scripts run
    doc = fixture.build_doc()
    doc["device"]["model"] = "synthetic phone"
    doc["device"]["buildFingerprint"] = "synthetic/fingerprint"
    doc["sensor"] = {"width": width, "height": height, "cfa": "GBRG", "whiteLevel": sc.WHITE, "blackLevel": [sc.BLACK] * 4}
    entry = doc["noise"]["isos"][0]
    entry.update({"iso": iso, "exposureNs": EXPOSURE_NS, "a": [a] * 4, "b": [b] * 4, "halRatio": 1.0,
                  "spatialCorrelationFactor": 1.0, "noiseShape": [1.0] * 8, "fitQuality": "good", "fitRmsRelative": 0.02})
    doc["noise"]["isos"] = [entry]
    doc["noise"]["darkCurrent"] = []
    doc["hotPixels"].update({"status": "skipped", "reason": "synthetic", "isos": [], "maxExposureNs": 0})
    doc["shading"].update({"status": "skipped", "reason": "synthetic", "rawCornerToCentre": None, "halMapCornerToCentre": None,
                           "iso": None})
    calib_store.write_store(camera_dir, doc, None, None)
    return Path(camera_dir)

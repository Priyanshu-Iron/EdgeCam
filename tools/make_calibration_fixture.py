"""Write the shared calibration fixture store (schema version 1).

Usage: python tools/make_calibration_fixture.py testdata/calibration_v1
Writes <out>/0/calibration.json, hotpixels.bin and shading_gain.bin.
"""
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

from edgecam_tools import calib_store  # noqa: E402


def build_doc():
    return {
        "schemaVersion": 1,
        "cameraId": "0",
        "createdAt": "2026-12-11T00:00:00Z",
        "toolVersion": "fixture",
        "source": "calibration-run",
        "runIds": ["fixture"],
        "device": {"model": "motorola edge 70", "buildFingerprint": "fixture/fingerprint"},
        "sensor": {"width": 64, "height": 48, "cfa": "GBRG", "whiteLevel": 1023,
                   "blackLevel": [64, 64, 64, 64]},
        "channelOrder": "cfaPosition",
        "noise": {
            "model": "variance = a * signal + b",
            "isos": [
                {"iso": 100, "exposureNs": 10000000,
                 "a": [0.10, 0.11, 0.12, 0.13], "b": [0.50, 0.51, 0.52, 0.53],
                 "signalRangeDn": [1.0, 800.0], "points": 20, "fitRmsRelative": 0.05,
                 "fitQuality": "good", "spatialCorrelationFactor": 1.0,
                 "noiseShape": [1, 1, 1, 1, 1, 1, 1, 1], "halRatio": 0.07},
                {"iso": 1600, "exposureNs": 10000000,
                 "a": [1.6, 1.7, 1.8, 1.9], "b": [8.0, 8.1, 8.2, 8.3],
                 "signalRangeDn": [2.0, 700.0], "points": 18, "fitRmsRelative": 0.12,
                 "fitQuality": "fair", "spatialCorrelationFactor": 1.25,
                 "noiseShape": [1.4, 1.2, 1.1, 1.0, 0.95, 0.9, 0.85, 0.8], "halRatio": 0.47},
            ],
            "darkCurrent": [
                {"iso": 1600, "exposuresNs": [10000000, 2000000000],
                 "varianceDn2": [[8, 8, 8, 8], [10, 10, 10, 10]],
                 "meanOffsetDn": [[0, 0, 0, 0], [0.5, 0.5, 0.5, 0.5]]},
            ],
        },
        "hotPixels": {"status": "measured", "reason": None, "file": None, "count": 0,
                      "detectionSigma": 8.0, "isos": [1600], "maxExposureNs": 2000000000},
        "shading": {"status": "measured", "reason": None, "rawShadingApplied": False,
                    "rawCornerToCentre": [0.28, 0.27, 0.25, 0.28],
                    "halMapCornerToCentre": [3.26, 3.2, 3.77, 3.26],
                    "iso": 1600, "file": None, "gridWidth": 0, "gridHeight": 0},
        "halHotPixelCorrection": {"verdict": "inconclusive", "reason": "no high-quality-mode frames",
                                  "offCount": 0, "onCount": 0},
        "colour": {"status": "skipped", "reason": "no ColorChecker available"},
        "skipped": [
            {"item": "colour", "reason": "no ColorChecker available"},
            {"item": "halHotPixelCorrection", "reason": "no high-quality-mode frames"},
        ],
    }


def build_hot_pixels():
    return np.array([(5, 7, 10.0, 0.0), (20, 7, 0.0, 40.0), (63, 47, 2.5, 1.5)],
                    dtype=calib_store.HOT_PIXEL_DTYPE)


def build_gains(grid_w=4, grid_h=3):
    gy, gx, p = np.meshgrid(np.arange(grid_h), np.arange(grid_w), np.arange(4), indexing="ij")
    return (1 + 0.1 * (gx + gy) + 0.01 * p).astype("<f4")


def main(argv):
    if len(argv) != 2:
        print(__doc__)
        return 2
    calib_store.write_store(Path(argv[1]) / "0", build_doc(), build_hot_pixels(), build_gains())
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

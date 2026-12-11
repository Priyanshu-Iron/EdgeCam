import copy
import json
import pathlib
import sys

import numpy as np
import tifffile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import isp_check  # noqa: E402

SIZE = 1024
BLACK = [64, 64, 64, 64]


def make_burst(folder, level, noise, seed, frames=3, noise_profile=None):
    folder.mkdir(parents=True)
    rng = np.random.default_rng(seed)
    entries = []
    for i in range(frames):
        yy, xx = np.mgrid[0:SIZE, 0:SIZE]
        vignette = 1.0 - 0.2 * ((xx - SIZE / 2) ** 2 + (yy - SIZE / 2) ** 2) / (SIZE / 2) ** 2 if level > 100 else 1.0
        arr = np.clip(np.round(level * vignette + rng.normal(0, noise, (SIZE, SIZE))), 0, 1023).astype(np.uint16)
        name = f"frame_{i:02d}.dng"
        tifffile.imwrite(folder / name, arr, photometric="minisblack")
        entry = {"file": name, "complete": True, "dropped": False, "sensorTimestampNs": i, "blackLevel": BLACK, "whiteLevel": 1023}
        if i == 0 and noise_profile:
            entry["noiseProfile"] = noise_profile
            entry["dynamicBlackLevel"] = [float(b) for b in BLACK]
        entries.append(entry)
    (folder / "burst.json").write_text(json.dumps({"width": SIZE, "height": SIZE, "frames": entries}))


def build(tmp_path):
    root = tmp_path / "bursts"
    isos = [100, 400]
    evidence = {"darkBursts": [], "flatBursts": []}
    for k, iso in enumerate(isos):
        make_burst(root / f"dark{k}", 66, 1.5, k)
        make_burst(root / f"flat{k}", 400, 4.0, 10 + k, noise_profile=[2e-4, 1e-6] * 4)
        evidence["darkBursts"].append(f"dark{k}")
        evidence["flatBursts"].append(f"flat{k}")
    evidence["measurements"] = [{"iso": iso, "plane": p} for iso in isos for p in range(4)]
    pc = isp_check.recompute(evidence, root)
    evidence.update(pc)
    return root, evidence


def write_profile(tmp_path, evidence):
    path = tmp_path / "device_profile.json"
    path.write_text(json.dumps({"cameras": {"0": {"tests": {"rawIsClean": {"evidence": evidence}}}}}))
    return path


def test_recompute_shapes_and_values(tmp_path):
    _, evidence = build(tmp_path)
    assert len(evidence["measurements"]) == 8
    assert set(evidence["blackLevelOffsetDn"]) == {"100", "400"}
    assert len(evidence["cornerToCentreRatio"]) == 4
    assert all(abs(m["darkSignalDn"] - 2.0) < 0.2 for m in evidence["measurements"])
    assert all(m["varianceRatio"] is not None and m["varianceRatio"] > 0 for m in evidence["measurements"])
    assert all(r < 0.95 for r in evidence["cornerToCentreRatio"])


def test_matching_phone_values_exit_0_and_write_report(tmp_path):
    root, evidence = build(tmp_path)
    profile = write_profile(tmp_path, evidence)
    assert isp_check.main([str(profile), str(root)]) == 0
    assert (tmp_path / "isp_crosscheck.json").is_file()


def test_value_off_by_more_than_2_percent_exits_1(tmp_path):
    root, evidence = build(tmp_path)
    bad = copy.deepcopy(evidence)
    bad["measurements"][0]["darkSignalDn"] *= 1.05
    assert isp_check.main([str(write_profile(tmp_path, bad)), str(root)]) == 1


def test_small_correlation_difference_is_accepted(tmp_path):
    root, evidence = build(tmp_path)
    ok = copy.deepcopy(evidence)
    ok["measurements"][0]["corrH"] += 0.004
    assert isp_check.main([str(write_profile(tmp_path, ok)), str(root)]) == 0
    ok["measurements"][0]["corrH"] += 0.004
    assert isp_check.main([str(write_profile(tmp_path, ok)), str(root)]) == 1


def test_unmeasured_isos_key_and_null_variance_ratio_are_tolerated(tmp_path):
    root, evidence = build(tmp_path)
    phone = copy.deepcopy(evidence)
    phone["unmeasuredIsos"] = [400]
    for m in phone["measurements"]:
        if m["iso"] == 400:
            m["varianceRatio"] = None
    assert isp_check.main([str(write_profile(tmp_path, phone)), str(root)]) == 0

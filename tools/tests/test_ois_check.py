import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.shift import ois_verdict  # noqa: E402

# ois_verdict(slope, r_squared, predicted_rms_px, rms_ratio, pairs)
@pytest.mark.parametrize("args,expected", [
    ((0.06, 0.07, 5, 0.06, 80), ("works", None)),
    ((0.3, 0.9, 5, 0.39, 80), ("works", None)),
    ((0.3, 0.9, 5, 0.41, 80), ("inconclusive", "slope between thresholds")),
    ((0.9, 0.9, 5, 0.9, 80), ("does_not_work", None)),
    ((0.8, 0.5, 5, 0.8, 80), ("does_not_work", None)),
    ((0.8, 0.49, 5, 0.8, 80), ("inconclusive", "image shift does not track the gyro")),
    ((0.7, 0.9, 5, 0.7, 80), ("inconclusive", "slope between thresholds")),
    ((0.5, 0.2, 5, 0.5, 80), ("inconclusive", "image shift does not track the gyro")),
    ((0.06, 0.07, 1.9, 0.06, 80), ("inconclusive", "hand motion too small")),
    ((0.06, 0.07, 5, 0.06, 19), ("inconclusive", "too few usable frame pairs")),
    ((0.06, 0.07, 5, 0.06, 20), ("works", None)),
    ((0.9, 0.9, 1.0, 0.9, 80), ("inconclusive", "hand motion too small")),
    ((0.9, 0.9, 5, 0.9, 3), ("inconclusive", "too few usable frame pairs")),
])
def test_verdict(args, expected):
    assert ois_verdict(*args) == expected


def _scene_stats(measured_scale, noise, n=90, seed=0):
    import ois_check
    rng = np.random.default_rng(seed)
    predicted = rng.standard_normal((n, 2)) * 4
    measured = measured_scale * predicted + rng.standard_normal((n, 2)) * noise
    return ois_check.summarise({1: (measured, predicted, 0)})


def test_summarise_good_ois_is_works():
    s = _scene_stats(0.06, 0.15)
    assert s["rmsRatio"] < 0.2 and s["pairs"] == 90 and s["rejectedPairs"] == 0
    assert s["measuredRmsPx"] > 0 and s["predictedRmsPx"] > 2
    assert ois_verdict(s["slope"], s["rSquared"], s["predictedRmsPx"], s["rmsRatio"], s["pairs"]) == ("works", None)


def test_summarise_no_ois_is_does_not_work():
    s = _scene_stats(0.9, 0.15)
    assert abs(s["rmsRatio"] - 0.9) < 0.1
    assert ois_verdict(s["slope"], s["rSquared"], s["predictedRmsPx"], s["rmsRatio"], s["pairs"])[0] == "does_not_work"


def test_summarise_drops_nan_pairs_and_counts_them():
    import ois_check
    rng = np.random.default_rng(1)
    p = rng.standard_normal((40, 2)) * 4
    m = 0.5 * p
    m[:5] = np.nan
    s = ois_check.summarise({1: (m, p, 5), 3: (0.5 * p[:10], p[:10], 0)})
    assert s["pairs"] == 35 + 10
    assert s["rejectedPairs"] == 5
    assert set(s["gaps"]) == {"1", "3"}
    assert s["gaps"]["1"]["pairs"] == 35 and s["gaps"]["1"]["rejectedPairs"] == 5


def test_flat_images_are_rejected_not_zero():
    import ois_check
    flat = [np.full((64, 64), 5.0) for _ in range(8)]
    times = [i * 33_000_000 for i in range(8)]
    gyro = [{"timestampNs": t, "x": 0.0, "y": 0.05, "z": 0.0} for t in range(-50_000_000, 300_000_000, 5_000_000)]
    out = ois_check.analyse_images(flat, times, gyro, 2000.0, (1, 3, 5))
    for gap, (m, p, rejected) in out.items():
        assert rejected == len(p) == 8 - gap
        assert np.isnan(m).all()
    s = ois_check.summarise(out)
    assert s["pairs"] == 0 and s["rejectedPairs"] == 7 + 5 + 3
    assert ois_verdict(s["slope"], s["rSquared"], s["predictedRmsPx"], s["rmsRatio"], s["pairs"])[0] == "inconclusive"


def test_analyse_images_tracks_synthetic_motion():
    import ois_check
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
    from test_shift import _fourier_shift, _image
    base = _image(4, 128)
    # the scene moves 1 px per frame in x (green-plane pixels), i.e. 2 px at full resolution
    images = [_fourier_shift(base, float(i), 0.0) for i in range(8)]
    times = [i * 100_000_000 for i in range(8)]
    rate = 2.0 / 0.1 / 2000.0  # rad/s giving 2 px per frame at focal 2000
    gyro = [{"timestampNs": t, "x": 0.0, "y": rate, "z": 0.0} for t in range(-100_000_000, 900_000_000, 10_000_000)]
    out = ois_check.analyse_images(images, times, gyro, 2000.0, (1, 3))
    m, p, rejected = out[3]
    assert rejected == 0 and len(m) == 5
    assert np.allclose(np.abs(m[:, 0]), 6.0, atol=0.3) and np.allclose(np.abs(p[:, 0]), 6.0, atol=0.3)


def _profile_with_ois(tmp_path, evidence):
    import json
    path = tmp_path / "device_profile.json"
    path.write_text(json.dumps({
        "buildFingerprint": "fp",
        "cameras": {"0": {"advertised": {"android.sensor.info.pixelArraySize": [4000, 3000]},
                          "tests": {"ois": {"verdict": "inconclusive", "evidence": evidence}}}},
    }))
    return path


def _stats(slope, r2, ratio):
    return {"slope": slope, "rSquared": r2, "predictedRmsPx": 5.0, "measuredRmsPx": 5.0 * ratio, "rmsRatio": ratio,
            "pairs": 87, "rejectedPairs": 0, "gaps": {}}


def test_empty_ois_on_requested_configuration_is_skipped(tmp_path, monkeypatch, capsys):
    import json
    import ois_check

    calls = []

    def fake_analyse(folders, root, focal, width):
        calls.append(list(folders))
        return _stats(0.3, 0.9, 0.3)

    monkeypatch.setattr(ois_check, "analyse_configuration", fake_analyse)
    profile = _profile_with_ois(tmp_path, {
        "default": ["d1", "d2", "d3"], "oisOnRequested": [], "focalLengthPx": 3000.0,
        "oisOnRequestedError": {"code": 5, "message": "request failed"},
    })
    assert ois_check.main([str(profile), str(tmp_path)]) == 0
    assert calls == [["d1", "d2", "d3"]]
    out = capsys.readouterr().out
    assert "oisOnRequested skipped" in out
    assert "request failed" in out
    result = json.loads((tmp_path / "profile_overrides.json").read_text())["cameras"]["0"]["ois"]
    assert result["verdict"] == "works"
    assert result["evidence"]["oisOnRequested"]["skipped"] == "no bursts"
    assert result["evidence"]["oisOnRequested"]["error"] == {"code": 5, "message": "request failed"}
    assert "oisOnRequestedVerdict" not in result.get("configuration", {})


def test_both_configurations_analysed_when_present(tmp_path, monkeypatch):
    import json
    import ois_check

    calls = []
    monkeypatch.setattr(ois_check, "analyse_configuration",
                        lambda folders, *a: calls.append(list(folders)) or (_stats(0.06, 0.07, 0.06) if folders == ["d1"] else _stats(0.9, 0.9, 0.9)))
    profile = _profile_with_ois(tmp_path, {"default": ["d1"], "oisOnRequested": ["o1"], "focalLengthPx": 3000.0})
    assert ois_check.main([str(profile), str(tmp_path)]) == 0
    assert calls == [["d1"], ["o1"]]
    result = json.loads((tmp_path / "profile_overrides.json").read_text())["cameras"]["0"]["ois"]
    assert result["verdict"] == "works"
    assert result["configuration"]["oisOnRequestedVerdict"] == "does_not_work"

import json
import pathlib
import struct
import sys

import numpy as np
import pytest
import tifffile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import burst, metrics  # noqa: E402

TIME_L_SAMPLE = ("        1.23 real         0.90 user         0.20 sys\n"
                 "           123456789  maximum resident set size\n"
                 "                   0  average shared memory size\n")


def test_highpass_sigma_of_white_noise():
    rng = np.random.default_rng(1)
    noise = rng.normal(0, 3, (512, 512))
    assert metrics.highpass_sigma(noise) == pytest.approx(3.0, rel=0.02)


def test_highpass_sigma_ignores_smooth_ramp():
    rng = np.random.default_rng(2)
    ramp = np.linspace(0, 100, 512)[None, :] * np.ones((512, 1))
    assert metrics.highpass_sigma(ramp + rng.normal(0, 3, (512, 512))) == pytest.approx(3.0, rel=0.02)


def test_flattest_patches_avoid_textured_quadrant():
    rng = np.random.default_rng(3)
    plane = 200 + rng.normal(0, 2, (512, 512))
    plane[:256, :256] += rng.normal(0, 30, (256, 256))
    patches = metrics.flattest_patches(plane, lambda mean: 0.5 * mean + 4.0, count=32, size=64)
    assert len(patches) == 32
    assert all(not (x < 256 and y < 256) for x, y in patches)


def test_flattest_patches_rank_by_energy_relative_to_signal_variance():
    # Same noise energy everywhere, but the bright half is expected to be noisier, so it ranks as flatter.
    rng = np.random.default_rng(4)
    plane = np.full((128, 256), 100.0)
    plane[:, 128:] = 1000.0
    plane += rng.normal(0, 3, plane.shape)
    patches = metrics.flattest_patches(plane, lambda mean: mean, count=4, size=64)
    assert all(x >= 128 for x, y in patches)


def test_noise_reduction_of_half_noise_is_two():
    rng = np.random.default_rng(5)
    noise = rng.normal(0, 4, (256, 256))
    patches = [(0, 0), (64, 0), (0, 64), (128, 128)]
    assert metrics.noise_reduction(noise, noise / 2, patches) == pytest.approx(2.0, rel=0.03)


def test_noise_reduction_without_patches_is_none():
    z = np.zeros((64, 64))
    assert metrics.noise_reduction(z, z, []) is None


def test_parse_time_l():
    assert metrics.parse_time_l(TIME_L_SAMPLE) == {"wall_s": 1.23, "max_rss_bytes": 123456789}


def test_parse_time_l_missing_fields_are_none():
    assert metrics.parse_time_l("nothing here") == {"wall_s": None, "max_rss_bytes": None}


def test_alignment_summary():
    report = {"alignment": [{"medianResidualRatio": 1.0, "p90ResidualRatio": 1.5},
                            {"medianResidualRatio": 1.2, "p90ResidualRatio": 2.5},
                            {"medianResidualRatio": 3.0, "p90ResidualRatio": 2.0}]}
    s = metrics.alignment_summary(report)
    assert s == {"median_residual": 1.2, "max_p90_residual": 2.5}


def test_alignment_summary_missing_is_none():
    assert metrics.alignment_summary({}) == {"median_residual": None, "max_p90_residual": None}
    assert metrics.alignment_summary({"alignment": []}) == {"median_residual": None, "max_p90_residual": None}


def test_merged_plane_dn_full_scale_is_white_minus_black(tmp_path):
    frame = np.full((8, 8), 65535, dtype=np.uint16)
    tifffile.imwrite(tmp_path / "m.dng", frame, photometric="cfa",
                     extratags=[(33421, 3, 2, (2, 2), True), (33422, 1, 4, bytes([1, 2, 0, 1]), True)])
    plane = metrics.merged_plane_dn(tmp_path / "m.dng", white=1023, black=64, position=0)
    assert plane.shape == (4, 4)
    assert np.allclose(plane, 1023 - 64)


def test_merged_plane_dn_picks_cfa_position(tmp_path):
    frame = np.zeros((8, 8), dtype=np.uint16)
    frame[1::2, 0::2] = 65535
    tifffile.imwrite(tmp_path / "m.dng", frame, photometric="cfa",
                     extratags=[(33421, 3, 2, (2, 2), True), (33422, 1, 4, bytes([1, 2, 0, 1]), True)])
    assert metrics.merged_plane_dn(tmp_path / "m.dng", 1000, 0, 2).min() == pytest.approx(1000)
    assert metrics.merged_plane_dn(tmp_path / "m.dng", 1000, 0, 1).max() == 0


def test_gain_map_layout_from_cpp_writer_is_detected(tmp_path):
    """112 bytes: count, then one GainMap (id 9, version 1.3.0.0, flags 0, size 76 + 4 * 4) with a 2 x 2 map."""
    op = struct.pack(">I", 1) + struct.pack(">IIII", 9, 0x01030000, 0, 76 + 16)
    op += struct.pack(">IIIIIIIIII", 0, 0, 8, 8, 0, 1, 2, 2, 2, 2)
    op += struct.pack(">dddd", 1.0, 1.0, 0.0, 0.0) + struct.pack(">I", 1) + struct.pack(">4f", 1.0, 1.1, 1.2, 1.3)
    assert len(op) == 112
    tifffile.imwrite(tmp_path / "g.dng", np.zeros((8, 8), np.uint16), photometric="minisblack",
                     extratags=[(51009, 7, len(op), op, True)])
    assert burst.has_gain_map(tmp_path / "g.dng")
    tifffile.imwrite(tmp_path / "n.dng", np.zeros((8, 8), np.uint16), photometric="minisblack")
    assert not burst.has_gain_map(tmp_path / "n.dng")


TIME_L_TAIL = """        0.42 real         0.30 user         0.05 sys
            12345678  maximum resident set size
                 123  page reclaims
"""


def test_cli_error_message_prefers_report_json(tmp_path):
    report = tmp_path / "report.json"
    report.write_text(json.dumps({"error": {"code": "kCalibrationMismatch", "message": "calibration is for camera 2"}}))
    stderr = "pipeline-cli: calibration is for camera 2\n" + TIME_L_TAIL
    assert metrics.cli_error_message(stderr, report) == "calibration is for camera 2"


def test_cli_error_message_last_tagged_stderr_line_without_report(tmp_path):
    stderr = ("warning: build fingerprint differs\n"
              "pipeline-cli: first message\n"
              "pipeline-cli: unknown option --frobnicate\n"
              "usage: pipeline-cli <burst folder> --out <dir> ...\n" + TIME_L_TAIL)
    assert metrics.cli_error_message(stderr, tmp_path / "absent.json") == "pipeline-cli: unknown option --frobnicate"


def test_cli_error_message_ignores_report_without_error_and_falls_back(tmp_path):
    report = tmp_path / "report.json"
    report.write_text(json.dumps({"timingsMs": {"total": 1}}))
    assert metrics.cli_error_message(TIME_L_TAIL, report) == "no message"


def test_clipped_fraction_counts_merged_samples_at_black():
    merged = np.ones((128, 128))
    merged[:64, :32] = 0.0          # half of the first 64x64 patch, none of the second
    assert metrics.clipped_fraction(merged, [(0, 0), (64, 64)], 64) == pytest.approx(0.25)
    assert metrics.clipped_fraction(merged, [], 64) == 0.0

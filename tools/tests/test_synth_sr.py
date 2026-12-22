import json
import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import burst, calib_store, chart, synth_burst, synth_sr


def _green(frame):
    """GBRG: green sits where row + column is even."""
    y, x = np.indices(frame.shape)
    return (y + x) % 2 == 0


def test_write_frames_round_trip(tmp_path):
    rng = np.random.default_rng(0)
    frames = [rng.integers(0, 1024, (48, 64), dtype=np.uint16) for _ in range(2)]
    transform = [2.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.5]
    synth_burst.write_frames(tmp_path / "b", frames, neutral=(0.8, 1.0, 0.6), color_transform=transform, frame_interval_ns=50_000_000)
    doc = burst.load_manifest(tmp_path / "b")
    for entry, frame in zip(doc["frames"], frames):
        assert np.array_equal(burst.read_dng(tmp_path / "b" / entry["file"]), frame)
        assert entry["neutralPoint"] == [0.8, 1.0, 0.6] and entry["colorTransform"] == transform
        assert entry["iso"] == 1600 and entry["exposureTimeNs"] == 10_000_000
        assert entry["noiseProfile"][:2] == pytest.approx([0.5 / 959, 4.0 / 959**2])
    assert doc["frames"][1]["sensorTimestampNs"] - doc["frames"][0]["sensorTimestampNs"] == 50_000_000


def test_ramp_shift_exact():
    width, height, factor, margin = 64, 48, 8, 4
    x = (np.arange((width + 2 * margin) * factor) + 0.5) / factor
    canvas = np.tile(8.0 * x / 959.0, ((height + 2 * margin) * factor, 1))
    f0, f1 = synth_sr.frames_from_canvas(canvas, [(0, 0), (0.375, 0)], width, height, factor, margin, 0.1, 1.0, 11, noise=False)
    d = f1.astype(int) - f0.astype(int)
    green = _green(d)
    green[:, :2] = green[:, -2:] = False
    assert np.all(np.abs(d[green] + 3) <= 1)
    assert d[green].mean() == pytest.approx(-3, abs=0.05)


def test_integer_shift_exact():
    canvas, _ = synth_sr.render_canvas()
    f0, f1 = synth_sr.frames_from_canvas(canvas, [(0, 0), (2, 0)], 512, 384, 8, 4, 0.1, 1.0, 11, noise=False)
    assert np.array_equal(f1[:, 2:], f0[:, :-2])


def test_layout_and_flat(tmp_path):
    layout = synth_sr.write_sr_burst(tmp_path)
    assert len(list(tmp_path.glob("*.dng"))) == 8
    doc = json.loads((tmp_path / "layout.json").read_text())
    assert synth_sr.SrLayout.from_json(doc) == layout
    assert 1.5 <= doc["beta"] <= 3.5
    frame = burst.read_dng(tmp_path / burst.load_manifest(tmp_path)["frames"][0]["file"])
    x0, y0, x1, y1 = layout.flat_rect
    patch = frame[y0:y1, x0:x1]
    assert patch[_green(patch)].mean() == pytest.approx(447.6, abs=1.5)
    assert calib_store.validate(tmp_path / "calibration" / "0") == []


def test_zero_shift(tmp_path):
    synth_sr.write_sr_burst(tmp_path, frames=3, a=0.0, b=0.0, zero_shift=True)
    frames = [burst.read_dng(p) for p in sorted(tmp_path.glob("*.dng"))]
    assert len(frames) == 3 and all(np.array_equal(frames[0], f) for f in frames[1:])


def test_default_shifts():
    s = synth_sr.default_shifts()
    assert len(s) == 8 and s[0] == (0.0, 0.0) and s == synth_sr.default_shifts()
    a = np.array(s)
    assert np.all((a >= 0) & (a < 2)) and np.array_equal(a * 8, np.rint(a * 8))
    with pytest.raises(ValueError, match="1/8"):
        synth_sr.frames_from_canvas(np.zeros((56 * 8, 72 * 8)), [(0.3, 0)], 64, 48, 8, 4, 0, 0, 1)


def test_chart_canvas_affine():
    canvas, affine = synth_sr.render_chart_canvas()
    assert canvas.shape == ((384 + 8) * 8, (512 + 8) * 8)
    frame = canvas.reshape(392, 8, 520, 8).mean(axis=(1, 3))[4:-4, 4:-4]
    found = chart.find_fiducials(frame)
    want = np.array(chart.FIDUCIALS_MM) @ affine[:, :2].T + affine[:, 2]
    assert found is not None and np.abs(np.array(found) - want).max() < 0.25

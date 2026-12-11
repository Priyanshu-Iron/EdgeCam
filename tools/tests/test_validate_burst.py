import json
import pathlib
import struct
import sys

import numpy as np
import tifffile

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

import validate_burst  # noqa: E402


def make_burst(folder, width=8, height=4, manifest_width=None, gain=False, missing=False, dropped=False):
    folder.mkdir()
    frames = []
    for i in range(2):
        name = f"frame_{i:02d}.dng"
        if not (missing and i == 1):
            extra = []
            if gain and i == 0:
                data = struct.pack(">I", 1) + struct.pack(">IIII", 9, 0x01030000, 0, 4) + b"\0\0\0\0"
                extra.append((51009, 7, len(data), data, True))
            tifffile.imwrite(folder / name, np.zeros((height, width), dtype=np.uint16), photometric="minisblack", extratags=extra)
        frames.append({"file": name, "complete": True, "dropped": False, "sensorTimestampNs": i})
    if dropped:
        frames.append({"file": None, "complete": False, "dropped": True, "sensorTimestampNs": 9})
    manifest = {"width": manifest_width or width, "height": height, "frames": frames}
    (folder / "burst.json").write_text(json.dumps(manifest))
    return folder


def test_valid_burst_exits_0(tmp_path, capsys):
    assert validate_burst.main([str(make_burst(tmp_path / "b"))]) == 0
    assert "FAIL" not in capsys.readouterr().out


def test_wrong_width_exits_1(tmp_path):
    assert validate_burst.main([str(make_burst(tmp_path / "b", manifest_width=10))]) == 1


def test_missing_dng_exits_1(tmp_path):
    assert validate_burst.main([str(make_burst(tmp_path / "b", missing=True))]) == 1


def test_gain_map_exits_1(tmp_path, capsys):
    assert validate_burst.main([str(make_burst(tmp_path / "b", gain=True))]) == 1
    assert "gain map present: RAW already has shading applied, so editors would correct twice" in capsys.readouterr().out


def test_dropped_entry_without_file_exits_0(tmp_path):
    assert validate_burst.main([str(make_burst(tmp_path / "b", dropped=True))]) == 0


def test_unparseable_manifest_exits_1(tmp_path):
    folder = make_burst(tmp_path / "b")
    (folder / "burst.json").write_text("{nope")
    assert validate_burst.main([str(folder)]) == 1


def test_extra_dng_count_mismatch_exits_1(tmp_path):
    folder = make_burst(tmp_path / "b")
    tifffile.imwrite(folder / "frame_99.dng", np.zeros((4, 8), dtype=np.uint16))
    assert validate_burst.main([str(folder)]) == 1

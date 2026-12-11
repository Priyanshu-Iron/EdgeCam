import json
import pathlib
import struct
import sys

import numpy as np
import pytest
import tifffile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import burst  # noqa: E402


def opcode_list(*ids):
    out = struct.pack(">I", len(ids))
    for oid in ids:
        out += struct.pack(">IIII", oid, 0x01030000, 0, 4) + b"\x00\x00\x00\x00"
    return out


def write_dng(path, array, opcodes=None):
    extra = []
    if opcodes is not None:
        extra.append((51009, 7, len(opcodes), opcodes, True))
    tifffile.imwrite(path, array, photometric="minisblack", extratags=extra)


def test_planes_split_cfa_positions():
    p = burst.planes(np.arange(16).reshape(4, 4), 0, 0, 4, 4)
    assert [x.ravel().tolist() for x in p] == [[0, 2, 8, 10], [1, 3, 9, 11], [4, 6, 12, 14], [5, 7, 13, 15]]


def test_planes_read_unsigned_and_honour_origin():
    frame = np.full((4, 4), 0xFFFF, dtype=np.uint16)
    assert burst.planes(frame, 2, 2, 2, 2)[0][0, 0] == 65535
    p = burst.planes(np.arange(36).reshape(6, 6), 2, 2, 2, 2)
    assert [x.item() for x in p] == [14, 15, 20, 21]


def test_centre_origin_is_centred_and_even():
    assert burst.centre_origin(4096, 3072, 512) == (1792, 1280)
    assert burst.centre_origin(4110, 3088, 512) == (1798, 1288)


def test_read_dng_returns_written_array(tmp_path):
    arr = (np.arange(24, dtype=np.uint16) * 2000).reshape(4, 6)
    write_dng(tmp_path / "a.dng", arr)
    out = burst.read_dng(tmp_path / "a.dng")
    assert out.dtype == np.uint16 and out.shape == (4, 6)
    assert np.array_equal(out, arr)


def test_has_gain_map(tmp_path):
    arr = np.zeros((4, 4), dtype=np.uint16)
    write_dng(tmp_path / "gain.dng", arr, opcode_list(9))
    write_dng(tmp_path / "other.dng", arr, opcode_list(1))
    write_dng(tmp_path / "none.dng", arr)
    assert burst.has_gain_map(tmp_path / "gain.dng") is True
    assert burst.has_gain_map(tmp_path / "other.dng") is False
    assert burst.has_gain_map(tmp_path / "none.dng") is False


def test_has_gain_map_finds_id_among_several(tmp_path):
    write_dng(tmp_path / "m.dng", np.zeros((4, 4), dtype=np.uint16), opcode_list(1, 9))
    assert burst.has_gain_map(tmp_path / "m.dng") is True


def test_load_manifest(tmp_path):
    (tmp_path / "burst.json").write_text(json.dumps({"width": 4}))
    assert burst.load_manifest(tmp_path) == {"width": 4}


def test_orientation_9_reads_without_tifffile_warning(tmp_path, caplog):
    arr = np.zeros((4, 4), dtype=np.uint16)
    tifffile.imwrite(tmp_path / "o.dng", arr, photometric="minisblack", extratags=[(274, 3, 1, 9, True)])
    with caplog.at_level("DEBUG"):
        burst.read_dng(tmp_path / "o.dng")
        burst.has_gain_map(tmp_path / "o.dng")
    assert [r for r in caplog.records if r.name.startswith("tifffile")] == []

import pathlib
import sys

import numpy as np
import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import cfa  # noqa: E402


def test_android_to_cfa_position():
    assert cfa.android_to_cfa_position("RGGB") == [0, 1, 2, 3]
    assert cfa.android_to_cfa_position("GRBG") == [1, 0, 3, 2]
    assert cfa.android_to_cfa_position("GBRG") == [2, 0, 3, 1]
    assert cfa.android_to_cfa_position("BGGR") == [3, 1, 2, 0]


def test_colour_at():
    assert [cfa.colour_at("GBRG", p) for p in range(4)] == ["G", "B", "R", "G"]


def test_split_planes():
    planes = cfa.split_planes(np.arange(16).reshape(4, 4))
    assert planes.shape == (4, 2, 2)
    assert planes[0].tolist() == [[0, 2], [8, 10]]
    assert planes[1].tolist() == [[1, 3], [9, 11]]
    assert planes[2].tolist() == [[4, 6], [12, 14]]
    assert planes[3].tolist() == [[5, 7], [13, 15]]


def test_read_hal_shading(tmp_path):
    data = np.zeros((13, 17, 4), dtype=np.float32)
    for i in range(4):
        data[..., i] = i
    p = tmp_path / "hal.bin"
    data.tofile(p)
    out = cfa.read_hal_shading(p, "GBRG")
    assert out.shape == (13, 17, 4)
    assert [float(out[0, 0, k]) for k in range(4)] == [1, 3, 0, 2]


def test_read_hal_shading_wrong_size(tmp_path):
    p = tmp_path / "bad.bin"
    np.zeros(10, dtype=np.float32).tofile(p)
    with pytest.raises(ValueError):
        cfa.read_hal_shading(p, "RGGB")


def test_frame_black():
    e = {"blackLevel": [64] * 4, "dynamicBlackLevel": [64.5] * 4}
    assert cfa.frame_black(e).tolist() == [64.5] * 4
    assert cfa.frame_black({"blackLevel": [64] * 4}).tolist() == [64.0] * 4

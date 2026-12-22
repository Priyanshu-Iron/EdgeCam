import pathlib
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools.components import label
from edgecam_tools.resample import bilinear


def _flood(mask):
    """Plain flood fill, the reference for label()."""
    out, n = np.zeros(mask.shape, dtype=int), 0
    for y, x in zip(*np.nonzero(mask)):
        if out[y, x]:
            continue
        n += 1
        stack = [(y, x)]
        out[y, x] = n
        while stack:
            a, b = stack.pop()
            for c, d in ((a - 1, b), (a + 1, b), (a, b - 1), (a, b + 1)):
                if 0 <= c < mask.shape[0] and 0 <= d < mask.shape[1] and mask[c, d] and not out[c, d]:
                    out[c, d] = n
                    stack.append((c, d))
    return out, n


def test_label_matches_flood_fill():
    rng = np.random.default_rng(0)
    for density in (0.1, 0.5, 0.6, 0.9):
        mask = rng.random((60, 80)) < density
        got, n = label(mask)
        want, m = _flood(mask)
        assert n == m and np.array_equal(got, want)
    assert label(np.zeros((4, 5), bool))[1] == 0
    assert label(np.ones((4, 5), bool))[1] == 1


def test_label_u_shape_and_diagonal():
    m = np.array([[1, 0, 1], [1, 0, 1], [1, 1, 1]], bool)
    assert label(m)[1] == 1
    assert label(np.eye(3, dtype=bool))[1] == 3  # diagonal neighbours are not connected


def test_bilinear():
    img = np.add.outer(10.0 * np.arange(4), np.arange(5.0))
    assert bilinear(img, np.array([1.25, 4.0]), np.array([2.5, 3.0])).tolist() == [26.25, 34.0]
    assert bilinear(img, np.array([-1.0, 9.0]), np.array([0.0, 0.0]), fill=-7).tolist() == [-7, -7]
    assert bilinear(img, np.array([-1.0, 9.0]), np.array([0.0, 0.0])).tolist() == [0, 4]
    rgb = np.stack([img, 2 * img], axis=2)
    assert bilinear(rgb, np.array([1.5]), np.array([1.0])).tolist() == [[11.5, 23.0]]

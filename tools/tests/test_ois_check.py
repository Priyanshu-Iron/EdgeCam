import pytest

from edgecam_tools.shift import ois_verdict


@pytest.mark.parametrize("args,expected", [
    ((0.3, 0.9, 5), ("works", None)),
    ((0.9, 0.9, 5), ("does_not_work", None)),
    ((0.7, 0.9, 5), ("inconclusive", "slope between thresholds")),
    ((0.3, 0.2, 5), ("inconclusive", "image shift does not track the gyro")),
    ((0.3, 0.9, 1.0), ("inconclusive", "hand motion too small")),
    ((0.8, 0.9, 5), ("does_not_work", None)),
    ((0.6, 0.9, 5), ("inconclusive", "slope between thresholds")),
])
def test_verdict(args, expected):
    assert ois_verdict(*args) == expected

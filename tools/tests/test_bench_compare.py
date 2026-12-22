import pathlib
import sys

import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from edgecam_tools import bench_compare as bc
from edgecam_tools.bench_compare import Cell, compare


def _is(result, outcome, margin):
    assert result[0] == outcome and result[1] == pytest.approx(margin, abs=1e-9)


def test_snr_win():
    _is(compare("snrS", Cell([30.1, 30.3, 29.9]), Cell([28.0, 28.4, 28.2])), "win", 1.9)
    _is(compare("snrS", Cell([28.0, 28.4, 28.2]), Cell([30.1, 30.3, 29.9])), "loss", 1.9)


def test_snr_tie_threshold():
    assert compare("snrS", Cell([30.1, 30.3, 29.9]), Cell([29.8, 30.0, 30.4]))[0] == "tie"


def test_snr_tie_spread():
    _is(compare("snrS", Cell([30, 31, 32]), Cell([29.0, 29.1, 29.2])), "tie", 1.9)


def test_relative():
    assert compare("mtf50Mm", Cell([1.00, 1.01, 1.00]), Cell([0.95, 0.95, 0.96]))[0] == "win"
    assert compare("mtf50Mm", Cell([1.00]), Cell([0.98]))[0] == "tie"


def test_lower_better():
    assert compare("meanDe", Cell([3.0, 3.1, 2.9]), Cell([4.5, 4.4, 4.6]))[0] == "win"
    assert compare("meanDe", Cell([4.5, 4.4, 4.6]), Cell([3.0, 3.1, 2.9]))[0] == "loss"


def test_crushed():
    crushed, number = Cell(["crushed"] * 3), Cell([5.0, 5.1, 4.9])
    assert compare("snrS", crushed, number) == ("loss", None) and compare("snrS", number, crushed) == ("win", None)
    assert compare("snrS", crushed, crushed)[0] == "tie"
    assert bc.summarise(Cell(["crushed", 5.0, "crushed"]))["crushed"] is True
    s = bc.summarise(Cell(["crushed", 5.0, 6.0]))  # crushed is the worst value, so the median shot is the 5.0
    assert s["crushed"] is False and s["median"] == 5.0 and s["n"] == 3


def test_crushed_even_count():
    """With two shots the median lies between them; half crushed is not a number."""
    assert bc.summarise(Cell(["crushed", 5.0]))["crushed"] is True


def test_hot_pixels_both():
    _is(compare("hotAfter", Cell([4]), Cell([10])), "win", 6)
    assert compare("hotAfter", Cell([40]), Cell([46]))[0] == "tie"
    assert compare("hotAfter", Cell([0]), Cell([4]))[0] == "tie"
    assert compare("hotAfter", Cell([0]), Cell([6]))[0] == "win"


def test_keeper():
    assert compare("keeper", Cell([15]), Cell([10]))[0] == "win"
    assert compare("keeper", Cell([15]), Cell([12]))[0] == "tie"


def test_difference_must_exceed_the_minimum():
    """D20 says exceeds: a difference exactly at the minimum, or exactly at the shot-to-shot range, is a tie."""
    assert compare("keeper", Cell([14]), Cell([10]))[0] == "tie" and compare("keeper", Cell([15]), Cell([10]))[0] == "win"
    assert compare("clippedSteps", Cell([2]), Cell([3]))[0] == "tie" and compare("clippedSteps", Cell([1]), Cell([3]))[0] == "win"
    assert compare("dr1", Cell([8.33]), Cell([8.0]))[0] == "tie"
    assert compare("snrS", Cell([30, 31, 32]), Cell([29, 29, 29]))[0] == "tie"


def test_not_measured():
    assert compare("snrS", Cell([]), Cell([1.0])) == ("not measured", None)
    assert compare("snrS", Cell([1.0]), Cell([])) == ("not measured", None)
    assert bc.summarise(Cell([])) == {"median": None, "range": None, "n": 0, "crushed": False}


def test_every_mode_metric_has_a_rule():
    for mode in bc.MODES.values():
        assert mode["primary"] in mode["metrics"]
        assert all(m in bc.RULES for m, _ in mode["metrics"])
    assert set(bc.MODES) == {"hdr", "night", "2x", "astro"}


def _results(mode, outcomes, opponent="gcam"):
    """Cells giving the wanted outcomes ("win", "loss", "tie", None) for the mode's metrics in order."""
    out = {}
    for (metric, condition), o in zip(bc.MODES[mode]["metrics"], outcomes):
        higher = bc.RULES[metric].better == "higher"
        a, b = {"win": (100, 1), "loss": (1, 100), "tie": (5, 5), None: (None, 5)}[o]
        if not higher:
            a, b = b if a is not None else None, a if a is not None else b
        out.setdefault(metric, {})[condition] = {"edgecam": Cell([] if a is None else [a]), opponent: Cell([b])}
    return out


def _night(primary, wins, losses):
    n = len(bc.MODES["night"]["metrics"])
    i = bc.MODES["night"]["metrics"].index(bc.MODES["night"]["primary"])
    rest = ["win"] * (wins - (primary == "win")) + ["loss"] * (losses - (primary == "loss"))
    rest += ["tie"] * (n - 1 - len(rest))
    return bc.mode_verdict(_results("night", rest[:i] + [primary] + rest[i:]), "night", "gcam")


def test_mode_verdict():
    v = _night("win", 4, 2)
    assert (v["verdict"], v["wins"], v["losses"], v["ties"], v["primary"]) == ("beats", 4, 2, 1, "win")
    assert _night("loss", 4, 2)["verdict"] == "mixed"
    assert _night("win", 2, 4)["verdict"] == "loses to"
    assert _night(None, 3, 0)["verdict"] == "not decided"
    assert _night("tie", 0, 0)["verdict"] == "mixed"
    assert bc.mode_verdict({}, "night", "stock")["verdict"] == "not decided"


def _all(outcome, **override):
    out = {}
    for mode in ("hdr", "night", "astro"):
        o = override.get(mode, outcome)
        for opponent in ("stock", "gcam"):
            for metric, conditions in _results(mode, [o] * len(bc.MODES[mode]["metrics"]), opponent).items():
                for condition, cells in conditions.items():
                    out.setdefault(metric, {}).setdefault(condition, {}).update(cells)
    return out


def test_success():
    assert bc.success(_all("win"))["verdict"] == "met"
    s = bc.success(_all("win", astro=None))
    assert s["verdict"] == "not decided" and any("Astro" in r for r in s["reasons"])
    assert bc.success(_all("win", hdr="tie"))["verdict"] == "not met"
    assert bc.success(_all("win", hdr="tie", astro=None))["verdict"] == "not met"


def test_sentence():
    assert (bc.sentence("snrS", "C1-night", "edgecam", "gcam", "loss", 2.1, "dB")
            == "EdgeCam loses to GCam on SNR (scene-referred) at C1-night by 2.1 dB.")
    assert bc.sentence("mtf50Mm", "C100-1x", "edgecam", "stock", "win", 0.05, "cycles/mm") == "EdgeCam beats the stock camera on MTF50 at C100-1x by 0.05 cycles/mm."
    assert bc.sentence("snrS", "C1-night", "edgecam", "gcam", "loss", None, "dB").endswith("(crushed to black).")
    assert "tie" in bc.sentence("snrS", "C1-night", "stock", "gcam", "tie", 0.1, "dB")
    assert "not measured" in bc.sentence("snrS", "C1-night", "edgecam", "gcam", "not measured", None, "dB")

"""Win, tie and loss between two apps, and the verdict per mode (M7 spec 11.1, 11.2). The rules were fixed before any
benchmark photo was taken and are never edited after a result is seen."""
import math
from dataclasses import dataclass, field

APPS = ("edgecam", "stock", "gcam")
OPPONENTS = ("stock", "gcam")
CRUSHED = "crushed"
APP_NAMES = {"edgecam": "EdgeCam", "stock": "the stock camera", "gcam": "GCam"}
MODE_NAMES = {"hdr": "HDR", "night": "Night", "2x": "2x", "astro": "Astro"}
SUCCESS_MODES = ("hdr", "night", "astro")


@dataclass(frozen=True)
class MetricRule:
    key: str
    better: str              # "higher" or "lower"
    min_abs: float | None    # the difference a win must exceed, in the metric's unit
    min_rel: float | None    # the same as a share of the larger value
    both: bool = False       # both must be exceeded (otherwise the one that applies)


RULES: dict[str, MetricRule] = {r.key: r for r in (
    MetricRule("snrS", "higher", 0.5, None), MetricRule("mtf50Mm", "higher", None, 0.03), MetricRule("acutance", "higher", 0.02, None),
    MetricRule("meanDe", "lower", 1.0, None), MetricRule("dr1", "higher", 0.33, None), MetricRule("clippedSteps", "lower", 1, None),
    MetricRule("clippedFraction", "lower", 0.005, None), MetricRule("brightnessAbs", "lower", 3, None), MetricRule("blackAbs", "lower", 3, None),
    MetricRule("keeper", "higher", 4, None), MetricRule("ghosts", "lower", 3, None), MetricRule("starCount", "higher", None, 0.10),
    MetricRule("fwhm", "lower", None, 0.05), MetricRule("skyNoise", "lower", None, 0.10), MetricRule("hotAfter", "lower", 5, 0.20, both=True),
    MetricRule("tempRise", "lower", 1.5, None),
)}
# metric -> (name in sentences and tables, unit)
LABELS = {
    "snrS": ("SNR (scene-referred)", "dB"), "mtf50Mm": ("MTF50", "cycles/mm"), "acutance": ("texture acutance", ""),
    "meanDe": ("mean Delta E", ""), "dr1": ("dynamic range", "stops"), "clippedSteps": ("clipped wedge steps", "steps"),
    "clippedFraction": ("clipped fraction", ""), "brightnessAbs": ("brightness error", "L*"), "blackAbs": ("black level error", "L*"),
    "keeper": ("keeper rate", "of 20"), "ghosts": ("ghosts", ""), "starCount": ("star count", "stars"), "fwhm": ("star FWHM", "px"),
    "skyNoise": ("sky noise", ""), "hotAfter": ("hot pixels after", ""), "tempRise": ("temperature rise", "degrees C"),
}
MODES: dict[str, dict] = {
    "hdr": {"metrics": [("snrS", "C100-1x"), ("snrS", "C20-photo"), ("mtf50Mm", "C100-1x"), ("acutance", "C100-1x"), ("dr1", "DR"),
                        ("clippedSteps", "DR"), ("clippedFraction", "WINDOW"), ("ghosts", "GHOST-PHOTO")], "primary": ("dr1", "DR")},
    "night": {"metrics": [("snrS", "C5-night"), ("snrS", "C1-night"), ("meanDe", "C5-night"), ("brightnessAbs", "C5-night"),
                          ("blackAbs", "C5-night"), ("keeper", "KEEPER"), ("ghosts", "GHOST-NIGHT")], "primary": ("snrS", "C5-night")},
    "2x": {"metrics": [("mtf50Mm", "C100-2x"), ("acutance", "C100-2x")], "primary": ("mtf50Mm", "C100-2x")},
    "astro": {"metrics": [("starCount", "ASTRO-SKY"), ("fwhm", "ASTRO-SKY"), ("skyNoise", "ASTRO-SKY"), ("hotAfter", "ASTRO-CAP"),
                          ("tempRise", "THERMAL")], "primary": ("starCount", "ASTRO-SKY")},
}


@dataclass
class Cell:
    """One app's values for a metric under one condition, one per shot; empty when not measured. snrS may hold "crushed"."""
    values: list[float | str] = field(default_factory=list)


def summarise(cell: Cell) -> dict:
    """A crushed shot is the worst value: the cell is crushed when its median shot is."""
    numbers = sorted(v for v in cell.values if v != CRUSHED)
    ranked = [-math.inf] * (len(cell.values) - len(numbers)) + numbers
    n = len(ranked)
    if n == 0:
        return {"median": None, "range": None, "n": 0, "crushed": False}
    median = (ranked[(n - 1) // 2] + ranked[n // 2]) / 2
    crushed = math.isinf(median)
    return {"median": None if crushed else median, "range": numbers[-1] - numbers[0] if numbers else None, "n": n, "crushed": crushed}


def compare(metric: str, a: Cell, b: Cell) -> tuple[str, float | None]:
    """(outcome for a, size of the difference of medians). The difference is None when a side is crushed or not measured."""
    rule = RULES[metric]
    sa, sb = summarise(a), summarise(b)
    if sa["n"] == 0 or sb["n"] == 0:
        return "not measured", None
    if sa["crushed"] or sb["crushed"]:
        return ("tie" if sa["crushed"] and sb["crushed"] else "loss" if sa["crushed"] else "win"), None
    d = sa["median"] - sb["median"]
    if rule.better == "lower":
        d = -d
    # Both limits hold together as their maximum, whether a metric has one of them or needs both exceeded.
    limits = [0.0]
    if rule.min_abs is not None:
        limits.append(rule.min_abs)
    if rule.min_rel is not None:
        limits.append(rule.min_rel * max(abs(sa["median"]), abs(sb["median"])))
    limits += [s["range"] for s in (sa, sb) if s["n"] > 1 and s["range"] is not None]
    exceeds = abs(d) > max(limits) + 1e-9  # so that rounding never turns an exact tie into a win
    return ("tie" if not exceeds else "win" if d > 0 else "loss"), abs(d)


def _cell(results: dict, metric: str, condition: str, app: str) -> Cell:
    return results.get(metric, {}).get(condition, {}).get(app) or Cell()


def mode_verdict(results: dict, mode: str, opponent: str) -> dict:
    """EdgeCam against one opponent. results: {metric: {condition: {app: Cell}}}. "primary" is the primary metric's outcome."""
    outcomes = {m: compare(m[0], _cell(results, *m, "edgecam"), _cell(results, *m, opponent))[0] for m in MODES[mode]["metrics"]}
    wins, losses, ties = (sum(o == k for o in outcomes.values()) for k in ("win", "loss", "tie"))
    primary = outcomes[MODES[mode]["primary"]]
    if primary == "not measured":
        verdict = "not decided"
    elif wins > losses and primary != "loss":
        verdict = "beats"
    elif losses > wins:
        verdict = "loses to"
    else:
        verdict = "mixed"
    return {"verdict": verdict, "wins": wins, "losses": losses, "ties": ties, "primary": primary}


def success(results: dict) -> dict:
    """The umbrella's criterion: EdgeCam beats both opponents in HDR, Night and Astro. One decided mode it does not win settles it."""
    failed, open_ = [], []
    for mode in SUCCESS_MODES:
        for opponent in OPPONENTS:
            v = mode_verdict(results, mode, opponent)["verdict"]
            line = f"{MODE_NAMES[mode]} against {APP_NAMES[opponent]}: {v}"
            if v == "not decided":
                open_.append(line)
            elif v != "beats":
                failed.append(line)
    return {"verdict": "not met" if failed else "not decided" if open_ else "met", "reasons": failed + open_}


def sentence(metric: str, condition: str, a: str, b: str, outcome: str, margin: float | None, unit: str) -> str:
    name, where = LABELS[metric][0], f"at {condition}"
    first, second = APP_NAMES[a], APP_NAMES[b]
    first = first[0].upper() + first[1:]
    if outcome == "not measured":
        return f"{first} against {second} on {name} {where}: not measured."
    if outcome == "tie":
        return f"{first} and {second} tie on {name} {where}."
    verb = "beats" if outcome == "win" else "loses to"
    if margin is None:
        return f"{first} {verb} {second} on {name} {where} ({'crushed to black' if outcome == 'loss' else 'the other is crushed to black'})."
    return f"{first} {verb} {second} on {name} {where} by {margin:.3g}{' ' + unit if unit else ''}."

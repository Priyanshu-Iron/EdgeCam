"""The benchmark's shot list (M7 spec 10): one JSON file read by the printable document, the session tool and the analysis."""
import json
from dataclasses import dataclass
from pathlib import Path

APPS = ("edgecam", "stock", "gcam")
APP_LABELS = {"edgecam": "EdgeCam", "stock": "Stock", "gcam": "GCam"}
DEFAULT = Path(__file__).resolve().parents[1] / "bench" / "shot_list.json"
# Runs counted as one entry each although an app takes as many photos as fit.
CONTINUOUS = "temperature"


@dataclass
class Setup:
    id: str
    session: str
    light: str
    lux: list[float]              # targets, one per light zone; empty when nothing is metered
    support: str
    distance_cm: int              # 0 for the sky
    modes: dict[str, str | None]  # app -> mode, None when the app is not used
    shots: dict[str, int]
    metrics: list[str]
    notes: str
    keep_input_burst: bool
    raw: bool
    order: list[str] | None = None  # a fixed app order in place of the rotation


@dataclass
class Session:
    id: str
    title: str
    when: str
    duration_min: int
    marks: bool  # the agent marks each setup over adb; False when no computer is present
    before: list[str]
    after: list[str]


_JSON_NAMES = {"distance_cm": "distanceCm", "keep_input_burst": "keepInputBurst", "duration_min": "durationMin"}


def _build(cls, doc: dict, optional=()):
    values = {}
    for name in cls.__dataclass_fields__:
        key = _JSON_NAMES.get(name, name)
        if key in doc:
            values[name] = doc[key]
        elif name not in optional:
            raise ValueError(f"{cls.__name__.lower()} {doc.get('id', '?')}: missing {key}")
    unknown = set(doc) - {_JSON_NAMES.get(n, n) for n in cls.__dataclass_fields__}
    if unknown:
        raise ValueError(f"{cls.__name__.lower()} {doc.get('id', '?')}: unknown field {sorted(unknown)[0]}")
    return cls(**values)


def load(path: Path = DEFAULT) -> tuple[list[Session], list[Setup]]:
    doc = json.loads(Path(path).read_text())
    if doc.get("schemaVersion") != 1:
        raise ValueError(f"{path}: schemaVersion must be 1")
    sessions = [_build(Session, d) for d in doc["sessions"]]
    setups = [_build(Setup, d, optional=("order",)) for d in doc["setups"]]
    for kind, items in (("session", sessions), ("setup", setups)):
        seen = set()
        for item in items:
            if item.id in seen:
                raise ValueError(f"duplicate {kind} id {item.id}")
            seen.add(item.id)
    known = {s.id for s in sessions}
    for s in setups:
        if s.session not in known:
            raise ValueError(f"setup {s.id}: unknown session {s.session}")
        for app in [*s.modes, *s.shots, *(s.order or [])]:
            if app not in APPS:
                raise ValueError(f"setup {s.id}: unknown app {app}")
        for app in APPS:
            n = s.shots.get(app)
            if not isinstance(n, int) or isinstance(n, bool) or n < 0:
                raise ValueError(f"setup {s.id}: shots of {app} must be a count, not {n!r}")
            if (s.modes.get(app) is None) != (n == 0):
                raise ValueError(f"setup {s.id}: {app} needs both a mode and shots, or neither")
    return sessions, setups


def app_order(setup_index_in_session: int) -> list[str]:
    k = setup_index_in_session % len(APPS)
    return [*APPS[k:], *APPS[:k]]


def expected_counts(session: str) -> dict[str, int]:
    setups = [s for s in load()[1] if s.session == session]
    return {app: sum(s.shots[app] for s in setups) for app in APPS}


def _setup_order(setup: Setup, index: int) -> list[str]:
    return [a for a in setup.order or app_order(index) if setup.shots[a] > 0]


def _count(setup: Setup, app: str) -> str:
    n = setup.shots[app]
    if CONTINUOUS in setup.metrics:
        return "15 minutes of continuous captures"
    return f"{n} photo{'s' if n != 1 else ''}"


LAYOUT = """## Layout

- **Chart wall (T, B1, B3):** the resolution chart (A4, landscape) in the centre of the frame. The ColorChecker taped to its right with a 2 cm gap, top edges level.
- **Wedge scene (WEDGE-CAL, DR):** the two wedge sheets side by side. For DR the lamp stands about 40 cm from the left sheet (at least 1000 lux) and a board shades the right one so that it reads at most 1/64 of the left.
- **Pendulum (GHOST-PHOTO, GHOST-NIGHT):** a small object on a 50 cm string, hung 30 cm in front of the chart, let go from a taped mark 20 cm to the side as the shutter is pressed.
"""
EQUIPMENT = """## Equipment

Lux meter, ColorChecker, tripod with phone clamp, one lamp (dimmable, or moved to set the lux), black tape and a folded cloth, a small object on a 50 cm string, a board for shade, the printed resolution chart and two printed wedge sheets, a window, and a clear moonless night away from lights.
"""


def render_markdown(sessions: list[Session], setups: list[Setup]) -> str:
    out = ["# M7 shot list", "", "Generated from `tools/bench/shot_list.json` by `tools/make_shot_list.py`. Edit the JSON file, not this one.", "",
           "| Session | What | When | About |", "|---|---|---|---|"]
    out += [f"| {s.id} | {s.title} | {s.when} | {s.duration_min} min |" for s in sessions]
    out += ["", EQUIPMENT, LAYOUT]
    for session in sessions:
        mine = [s for s in setups if s.session == session.id]
        out += [f"## Session {session.id}: {session.title}", "", f"{session.when}, about {session.duration_min} minutes.", "", "Before you start:", ""]
        out += [f"{i}. {line}" for i, line in enumerate(session.before, 1)]
        out.append("")
        for i, s in enumerate(mine):
            order = _setup_order(s, i)
            place = f"{s.support}, {s.distance_cm} cm" if s.distance_cm else s.support
            out += [f"### {s.id}: {s.light}", "", f"{place}. App order: {', '.join(APP_LABELS[a] for a in order)}."]
            if s.lux:
                out.append("Lux to read: " + " and ".join(f"{v:g}" for v in s.lux) + ".")
            if s.notes:
                out.append(s.notes)
            out += [""] + [f"- [ ] {APP_LABELS[a]} | {s.modes[a]} | {_count(s, a)}" for a in order] + [""]
        metered = [(s, zone, v) for s in mine for zone, v in enumerate(s.lux)]
        if metered:
            out += [f"### Lux log, session {session.id}", "", "| Setup | Target | Before | After |", "|---|---|---|---|"]
            for s, zone, v in metered:
                name = s.id if len(s.lux) == 1 else f"{s.id}, {('bright', 'dark')[zone]} sheet"
                out.append(f"| {name} | {v:g} | | |")
            out.append("")
        out += ["After the last setup:", ""] + [f"{i}. {line}" for i, line in enumerate(session.after, 1)] + [""]
    return "\n".join(out).rstrip("\n") + "\n"

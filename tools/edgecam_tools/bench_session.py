"""Attributing benchmark photos to apps and setups (M7 spec D26, 10.1). Apps are told apart by the package MediaStore records as
an image's owner, never by file name; setups by marks set over adb, or by the shot list's order when no computer was present.

A session folder holds session.json, images/<app>/ and thermal/.
"""
import json
import re
import subprocess
import tempfile
from pathlib import Path

from PIL import Image, ImageDraw, ImageOps

from . import bench_image, shot_list
from .shot_list import APPS, CONTINUOUS, Setup

ROOT = Path(__file__).resolve().parents[2]
COLUMNS = ("_id", "_display_name", "relative_path", "owner_package_name", "datetaken", "mime_type")
IDENTIFICATION_ORDER = ("stock", "gcam", "edgecam")
MAX_LUX_DRIFT = 0.10
RAW_SUFFIX, RAW_MIME = ".dng", "image/x-adobe-dng"


class SessionError(Exception):
    pass


def _adb(adb: str, *args: str) -> str:
    try:
        r = subprocess.run([adb, *args], capture_output=True, text=True)
    except OSError as e:
        raise SessionError(f"cannot run adb: {e}") from e
    if r.returncode != 0:
        raise SessionError(f"adb {args[0]} failed: {(r.stderr or r.stdout).strip()}")
    return r.stdout


def phone_time_ms(adb: str = "adb") -> int:
    text = _adb(adb, "shell", "date +%s%3N").strip()
    if not text.isdigit():
        raise SessionError(f"adb: unexpected phone time {text!r}")
    return int(text)


def _parse_row(line: str) -> dict | None:
    m = re.match(r"Row: \d+ (.*)$", line.rstrip("\r"))
    if not m:
        return None
    # Values are not quoted, so the text is split only in front of the columns that were asked for.
    parts = re.split(r", (?=(?:" + "|".join(COLUMNS[1:]) + r")=)", m.group(1))
    row = dict(p.split("=", 1) for p in parts)
    row = {k: None if v == "NULL" else v for k, v in row.items()}
    for k in ("_id", "datetaken"):
        row[k] = int(row[k]) if row.get(k) else None
    return row


def query_images(since_ms: int, adb: str = "adb") -> list[dict]:
    """MediaStore's images taken since the given phone time, oldest first."""
    out = _adb(adb, "shell", "content query --uri content://media/external/images/media --projection " + ":".join(COLUMNS)
               + f" --where 'datetaken>={int(since_ms)}'")
    rows = [r for r in map(_parse_row, out.splitlines()) if r and r["datetaken"] is not None]
    return sorted(rows, key=lambda r: (r["datetaken"], r["_id"]))


def package_version(pkg: str, adb: str = "adb") -> str | None:
    m = re.search(r"versionName=(\S+)", _adb(adb, "shell", f"dumpsys package {pkg}"))
    return m.group(1) if m else None


def edgecam_package() -> str:
    m = re.search(r'applicationId\s*=\s*"([^"]+)"', (ROOT / "app" / "build.gradle.kts").read_text())
    if not m:
        raise SessionError("no applicationId in app/build.gradle.kts")
    return m.group(1)


def _load(out: Path) -> dict:
    path = Path(out) / "session.json"
    if not path.is_file():
        raise SessionError(f"no session in {out}: run start first")
    return json.loads(path.read_text())


def _save(out: Path, doc: dict) -> None:
    path = Path(out) / "session.json"
    part = path.with_suffix(".partial")
    part.write_text(json.dumps(doc, indent=2) + "\n")
    part.replace(path)


def _session(session_id: str) -> shot_list.Session:
    for s in shot_list.load()[0]:
        if s.id == session_id:
            return s
    raise SessionError(f"unknown session {session_id}")


def _setups(session_id: str) -> list[Setup]:
    return [s for s in shot_list.load()[1] if s.session == session_id]


def start(out: Path, session: str, adb: str = "adb") -> dict:
    out = Path(out)
    _session(session)
    if (out / "session.json").exists():
        raise SessionError(f"{out} already holds a session")
    doc = {"schemaVersion": 1, "session": session, "startMs": phone_time_ms(adb),
           "fingerprint": _adb(adb, "shell", "getprop ro.build.fingerprint").strip(), "packages": {}, "versions": {}, "identification": [], "marks": []}
    out.mkdir(parents=True, exist_ok=True)
    _save(out, doc)
    return doc


def identify(out: Path, adb: str = "adb") -> dict:
    """Which package is which app: the first photo of three different packages, taken in the order stock, GCam, EdgeCam."""
    doc = _load(out)
    own = edgecam_package()
    if all(s.shots[a] == 0 for s in _setups(doc["session"]) for a in ("stock", "gcam")):
        doc["packages"], doc["identification"] = {"edgecam": own}, []
    else:
        first = {}
        for row in query_images(doc["startMs"], adb):
            if row["owner_package_name"] and row["owner_package_name"] not in first and len(first) < 3:
                first[row["owner_package_name"]] = row["_id"]
        if len(first) < 3:
            raise SessionError("need one identification shot in each of the three apps")
        doc["packages"] = dict(zip(IDENTIFICATION_ORDER, first))
        doc["identification"] = list(first.values())
        if doc["packages"]["edgecam"] != own:
            raise SessionError(f"the third identification shot is from {doc['packages']['edgecam']}, not {own}: "
                               "take them in the order stock, GCam, EdgeCam")
    doc["versions"] = {app: package_version(pkg, adb) for app, pkg in doc["packages"].items()}
    _save(out, doc)
    return doc


def mark(out: Path, setup: str, lux: float, lux_dark: float | None = None, adb: str = "adb", phase: str = "before") -> dict:
    """Photos from a "before" mark on belong to its setup, until the next one. An "after" mark only records the light. Marking a
    setup "before" again starts it over."""
    if phase not in ("before", "after"):
        raise SessionError(f"unknown phase {phase}")
    doc = _load(out)
    if setup not in {s.id for s in _setups(doc["session"])}:
        raise SessionError(f"setup {setup} is not in session {doc['session']}")
    entry = {"setup": setup, "atMs": phone_time_ms(adb), "lux": lux, "luxDark": lux_dark, "phase": phase}
    if phase == "after":
        before = next((m for m in reversed(doc["marks"]) if m["setup"] == setup and m["phase"] == "before"), None)
        if before is None:
            raise SessionError(f"setup {setup} has no mark from before it")
        drift = max(abs(b / a - 1) for a, b in ((before["lux"], lux), (before["luxDark"], lux_dark)) if a and b is not None)
        if drift > MAX_LUX_DRIFT:
            entry["warning"] = f"the light drifted by {drift:.0%}: repeat the setup"
    doc["marks"].append(entry)
    _save(out, doc)
    return entry


def _is_raw(row: dict) -> bool:
    return row.get("mime_type") == RAW_MIME or str(row.get("_display_name", "")).lower().endswith(RAW_SUFFIX)


def _by_marks(marks: list[dict], images: list[dict]):
    starts = sorted((m for m in marks if m["phase"] == "before"), key=lambda m: m["atMs"])
    last = {m["setup"]: m["atMs"] for m in starts}
    for row in images:
        current = [m for m in starts if m["atMs"] <= row["datetaken"]]
        if current and last[current[-1]["setup"]] == current[-1]["atMs"]:  # an earlier try of a repeated setup is dropped
            yield row, current[-1]["setup"]


def _by_sequence(images: list[dict], setups: list[Setup]):
    for app in APPS:
        slots = [s.id for s in setups for _ in range(s.shots[app]) if CONTINUOUS not in s.metrics]
        rest = next((s.id for s in setups if CONTINUOUS in s.metrics and s.shots[app]), None)
        k = -1
        for row in (r for r in images if r["app"] == app):
            if not _is_raw(row):
                k += 1
            setup = slots[max(k, 0)] if max(k, 0) < len(slots) else rest
            if setup is not None:
                yield row, setup


def assign(session_doc: dict, images: list[dict], setups: list[Setup]) -> list[dict]:
    """The images that belong to a setup, each with "setup", "app", "n" (from 1 per setup and app) and "kind" ("photo", or "raw" for
    a DNG saved beside photo n). Identification shots and other apps' images are left out."""
    apps = {pkg: app for app, pkg in session_doc["packages"].items()}
    skip = set(session_doc.get("identification", []))
    mine = [{**r, "app": apps[r["owner_package_name"]]} for r in sorted(images, key=lambda r: (r["datetaken"], r["_id"]))
            if r["owner_package_name"] in apps and r["_id"] not in skip]
    setups = [s for s in setups if s.session == session_doc["session"]]
    pairs = _by_marks(session_doc["marks"], mine) if session_doc["marks"] else _by_sequence(mine, setups)
    out, count = [], {}
    for row, setup in pairs:
        key = (setup, row["app"])
        raw = _is_raw(row)
        count[key] = count.get(key, 0) + (not raw)
        out.append({**row, "setup": setup, "n": max(count[key], 1), "kind": "raw" if raw else "photo"})
    return sorted(out, key=lambda r: (r["datetaken"], r["_id"]))


def _phone_path(row: dict) -> str:
    return "/sdcard/" + row["relative_path"].strip("/") + "/" + row["_display_name"]


def _need_packages(doc: dict) -> None:
    if not doc["packages"]:
        raise SessionError("the apps are not identified yet: run identify first")


def check(out: Path, adb: str = "adb") -> dict:
    """The latest marked setup's photo counts against the shot list. A photo the analysis could not read is named and not counted."""
    doc = _load(out)
    _need_packages(doc)
    latest = next((m for m in reversed(doc["marks"]) if m["phase"] == "before"), None)
    if latest is None:
        raise SessionError("no setup is marked yet")
    setups = _setups(doc["session"])
    setup = next(s for s in setups if s.id == latest["setup"])
    count, refused = {a: 0 for a in APPS}, []
    with tempfile.TemporaryDirectory() as tmp:
        for row in assign(doc, query_images(latest["atMs"], adb), setups):
            if row["setup"] != setup.id or row["kind"] == "raw":
                continue
            local = Path(tmp) / row["_display_name"]
            _adb(adb, "pull", _phone_path(row), str(local))
            try:
                bench_image.load(local)
                count[row["app"]] += 1
            except bench_image.UnsupportedImage as e:
                refused.append(f"{row['app']}: {e}")
            local.unlink()
    return {"setup": setup.id, "missing": {a: setup.shots[a] - n for a, n in count.items() if n < setup.shots[a]},
            "extra": {a: n - setup.shots[a] for a, n in count.items() if n > setup.shots[a]}, "refused": refused}


def pull(out: Path, adb: str = "adb") -> dict:
    """Copies every assigned image and the thermal logs, and records the images in session.json with their "file"."""
    out = Path(out)
    doc = _load(out)
    _need_packages(doc)
    assigned, used = assign(doc, query_images(doc["startMs"], adb), shot_list.load()[1]), set()
    for row in assigned:
        name = row["_display_name"]
        if (row["app"], name) in used:  # the same name from two folders of one app
            name = f"{row['_id']}_{name}"
        used.add((row["app"], name))
        row["file"] = f"images/{row['app']}/{name}"
        local = out / row["file"]
        local.parent.mkdir(parents=True, exist_ok=True)
        _adb(adb, "pull", _phone_path(row), str(local))
    folder = f"/sdcard/Android/data/{doc['packages']['edgecam']}/files/thermal"
    try:
        names = [n.strip() for n in _adb(adb, "shell", f"ls {folder}").splitlines()]
    except SessionError:
        names = []  # no thermal log was ever written
    doc["thermal"] = []
    for name in names:
        if name.endswith(".csv"):
            (out / "thermal").mkdir(exist_ok=True)
            _adb(adb, "pull", f"{folder}/{name}", str(out / "thermal" / name))
            doc["thermal"].append(f"thermal/{name}")
    doc["images"] = assigned
    _save(out, doc)
    return doc


def contact_sheet(out: Path, path: Path, thumb: int = 240) -> None:
    """Every pulled photo with its setup, app and number, to confirm the assignment by eye."""
    out = Path(out)
    photos = [i for i in _load(out).get("images", []) if i["kind"] == "photo"]
    if not photos:
        raise SessionError("no pulled photos: run pull first")
    columns, line = min(6, max(3, len(photos))), 18
    rows = -(-len(photos) // columns)
    sheet = Image.new("RGB", (columns * (thumb + 8), rows * (thumb + line + 8)), "white")
    draw = ImageDraw.Draw(sheet)
    for k, item in enumerate(photos):
        x, y = k % columns * (thumb + 8) + 4, k // columns * (thumb + line + 8) + 4
        try:
            with Image.open(out / item["file"]) as img:
                img.draft("RGB", (2 * thumb, 2 * thumb))  # decode JPEGs at reduced size
                small = ImageOps.exif_transpose(img).convert("RGB")
            small.thumbnail((thumb, thumb))
            sheet.paste(small, (x, y))
        except OSError:
            draw.rectangle((x, y, x + thumb, y + thumb), fill="#cccccc")
            draw.text((x + 6, y + 6), "cannot be read", fill="black")
        draw.text((x, y + thumb + 2), f"{item['setup']} {item['app']} {item['n']}", fill="black")
    sheet.save(path)

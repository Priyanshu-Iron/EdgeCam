"""The session tool against a fake adb: a script that answers from canned files and logs its arguments."""
import json
import os
import pathlib
import subprocess
import sys

import numpy as np
import pytest
from PIL import Image

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from edgecam_tools import bench_session as bs, shot_list

FAKE_ADB = r'''#!__PY__
import os, shutil, sys
root = os.environ["FAKE_ADB_DIR"]
args = sys.argv[1:]
with open(os.path.join(root, "log"), "a") as f:
    f.write("\t".join(args) + "\n")

def answer(name):
    path = os.path.join(root, name)
    if not os.path.exists(path):
        sys.exit("fake adb: no " + name)
    sys.stdout.write(open(path).read())
    sys.exit(0)

if args[0] == "pull":
    src = os.path.join(root, "phone", args[1].lstrip("/"))
    if not os.path.isfile(src):
        sys.exit("adb: error: failed to stat remote object " + args[1])
    shutil.copy(src, args[2])
    sys.exit(0)
cmd = " ".join(args[1:])
if cmd.startswith("date"): answer("date")
if cmd.startswith("getprop"): answer("fingerprint")
if cmd.startswith("content query"): answer("images")
if cmd.startswith("dumpsys package "): answer("package_" + cmd.split()[-1])
if cmd.startswith("ls "): answer("thermal_ls")
sys.exit("fake adb: unsupported " + cmd)
'''
T0 = 1_700_000_000_000
APPS = {"stock": "pkg.s", "gcam": "pkg.g", "edgecam": "com.edgecam.app"}


@pytest.fixture
def rig(tmp_path, monkeypatch):
    root = tmp_path / "fake"
    (root / "phone").mkdir(parents=True)
    adb = root / "adb"
    adb.write_text(FAKE_ADB.replace("__PY__", sys.executable))
    adb.chmod(0o755)
    monkeypatch.setenv("PATH", f"{root}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.setenv("FAKE_ADB_DIR", str(root))
    (root / "date").write_text(f"{T0}\n")
    (root / "fingerprint").write_text("maker/phone:17/X/1:user/release-keys\n")
    for app, pkg in APPS.items():
        (root / f"package_{pkg}").write_text(f"Packages:\n  Package [{pkg}] (abc):\n    versionCode=12 minSdk=26\n    versionName={app}-1.2\n")
    set_images(root, [])
    return root


def row(i, pkg, t, name=None, mime="image/jpeg"):
    return {"_id": i, "_display_name": name or f"IMG_{i}.jpg", "relative_path": "DCIM/Camera/", "owner_package_name": pkg, "datetaken": t, "mime_type": mime}


def set_images(root, rows):
    text = "".join(f"Row: {k} " + ", ".join(f"{a}={b}" for a, b in r.items()) + "\n" for k, r in enumerate(rows))
    (root / "images").write_text(text or "No result found.\n")


def put_photo(root, r, content=None):
    path = root / "phone" / "sdcard" / r["relative_path"] / r["_display_name"]
    path.parent.mkdir(parents=True, exist_ok=True)
    if content is None:
        Image.fromarray(np.full((30, 40, 3), 120, np.uint8)).save(path, "JPEG")
    else:
        path.write_bytes(content)


def test_query_parse(rig):
    rows = [row(12, "pkg.a", T0 + 3), row(11, "pkg.b", T0 + 1, "a, b=c.jpg"), row(14, "NULL", T0 + 2), row(13, "pkg.a", T0)]
    set_images(rig, rows)
    got = bs.query_images(T0 - 5)
    assert [r["_id"] for r in got] == [13, 11, 14, 12]
    assert got[1]["_display_name"] == "a, b=c.jpg" and got[2]["owner_package_name"] is None and got[0]["datetaken"] == T0
    log = (rig / "log").read_text()
    assert f"--where 'datetaken>={T0 - 5}'" in log  # quoted, or the phone's shell would take > as a redirection
    set_images(rig, [])
    assert bs.query_images(0) == []


def test_start(rig, tmp_path):
    out = tmp_path / "s"
    doc = bs.start(out, "B1")
    assert doc["session"] == "B1" and doc["startMs"] == T0 and doc["fingerprint"].startswith("maker/phone")
    assert json.loads((out / "session.json").read_text()) == doc
    with pytest.raises(bs.SessionError, match="already"):
        bs.start(out, "B1")
    with pytest.raises(bs.SessionError, match="B7"):
        bs.start(tmp_path / "t", "B7")


def test_identify(rig, tmp_path):
    bs.start(tmp_path, "B1")
    set_images(rig, [row(1, "pkg.s", T0 + 1), row(2, "pkg.s", T0 + 2), row(3, "pkg.g", T0 + 3)])
    with pytest.raises(bs.SessionError, match="need one identification shot in each of the three apps"):
        bs.identify(tmp_path)
    set_images(rig, [row(1, "pkg.s", T0 + 1), row(2, "pkg.g", T0 + 2), row(3, "com.edgecam.app", T0 + 3)])
    doc = bs.identify(tmp_path)
    assert doc["packages"] == APPS and doc["versions"] == {a: f"{a}-1.2" for a in APPS} and doc["identification"] == [1, 2, 3]
    set_images(rig, [row(1, "com.edgecam.app", T0 + 1), row(2, "pkg.g", T0 + 2), row(3, "pkg.s", T0 + 3)])
    with pytest.raises(bs.SessionError, match="com.edgecam.app"):
        bs.identify(tmp_path)


def test_identify_edgecam_only(rig, tmp_path):
    bs.start(tmp_path, "T")
    assert bs.identify(tmp_path)["packages"] == {"edgecam": "com.edgecam.app"}


def _doc(session, marks=(), identification=()):
    return {"session": session, "startMs": T0, "packages": APPS, "identification": list(identification),
            "marks": [{"setup": s, "atMs": t, "lux": 100.0, "luxDark": None, "phase": p} for s, t, p in marks]}


def _three(start, first_id):
    return [row(first_id + 3 * k + n, pkg, start + 10 * (3 * k + n)) for k, pkg in enumerate(APPS.values()) for n in range(3)]


def _summary(assigned):
    return sorted((a["setup"], a["app"], a["n"], a["_id"]) for a in assigned)


def test_assign_by_marks():
    setups = shot_list.load()[1]
    t0, t1 = T0 + 1000, T0 + 5000
    doc = _doc("B1", [("C100-1x", t0, "before"), ("C100-1x", t1 - 100, "after"), ("C100-2x", t1, "before")])
    images = [row(1, "pkg.s", T0 + 5), row(90, "other.app", t0 + 1)] + _three(t0 + 10, 10) + _three(t1 + 10, 30)
    got = _summary(bs.assign(doc, images, setups))
    assert len(got) == 18 and {g[3] for g in got} == {i["_id"] for i in images[2:]}
    assert got[:3] == [("C100-1x", "edgecam", 1, 16), ("C100-1x", "edgecam", 2, 17), ("C100-1x", "edgecam", 3, 18)]
    assert all((s == "C100-1x") == (i < 30) for s, _, _, i in got)


def test_repeated_setup_replaces_the_first_try():
    setups = shot_list.load()[1]
    doc = _doc("B1", [("C100-1x", T0 + 1000, "before"), ("C100-1x", T0 + 5000, "before")])
    got = bs.assign(doc, _three(T0 + 1010, 10) + _three(T0 + 5010, 30), setups)
    assert len(got) == 9 and min(g["_id"] for g in got) == 30


def test_raw_beside_photo():
    setups = shot_list.load()[1]
    doc = _doc("B2", [("WEDGE-CAL", T0 + 10, "before")])
    images = [row(1, APPS["edgecam"], T0 + 20), row(2, APPS["edgecam"], T0 + 20, "IMG_1.dng", "image/x-adobe-dng"), row(3, APPS["edgecam"], T0 + 30)]
    got = {a["_id"]: (a["kind"], a["n"]) for a in bs.assign(doc, images, setups)}
    assert got == {1: ("photo", 1), 2: ("raw", 1), 3: ("photo", 2)}


def test_assign_by_sequence():
    setups = shot_list.load()[1]
    images = [row(i, APPS["edgecam"], T0 + 100 * i) for i in range(1, 11)] + [row(50, "pkg.s", T0 + 1)] + [row(51 + i, "pkg.s", T0 + 2 + i) for i in range(4)]
    got = bs.assign(_doc("B4", identification=(1, 50)), images, setups)
    mine = [a["setup"] for a in got if a["app"] == "edgecam"]
    assert mine == ["ASTRO-SKY"] * 3 + ["ASTRO-CAP"] + ["THERMAL"] * 5
    assert [a["setup"] for a in got if a["app"] == "stock"] == ["ASTRO-SKY"] * 3 + ["ASTRO-CAP"]
    assert [a["n"] for a in got if a["setup"] == "THERMAL"] == [1, 2, 3, 4, 5]


def test_mark_and_check(rig, tmp_path):
    bs.start(tmp_path, "B1")
    set_images(rig, [row(1, "pkg.s", T0 + 1), row(2, "pkg.g", T0 + 2), row(3, "com.edgecam.app", T0 + 3)])
    bs.identify(tmp_path)
    with pytest.raises(bs.SessionError, match="GHOST-PHOTO"):
        bs.mark(tmp_path, "GHOST-PHOTO", 100)
    (rig / "date").write_text(f"{T0 + 1000}\n")
    m = bs.mark(tmp_path, "C100-1x", 100)
    assert m["atMs"] == T0 + 1000 and m["phase"] == "before"
    rows = [row(10 + i, "com.edgecam.app", T0 + 1100 + i) for i in range(3)] + [row(20 + i, "pkg.s", T0 + 1200 + i) for i in range(2)]
    heif = row(30, "pkg.g", T0 + 1300, "IMG_30.heic", "image/heic")
    set_images(rig, rows + [heif])
    for r in rows:
        put_photo(rig, r)
    put_photo(rig, heif, b"\0\0\0\x18ftypheic" + bytes(50))
    c = bs.check(tmp_path)
    assert c["setup"] == "C100-1x" and c["missing"] == {"stock": 1, "gcam": 3} and c["extra"] == {}
    assert len(c["refused"]) == 1 and "IMG_30.heic" in c["refused"][0] and "HEIF" in c["refused"][0]
    after = bs.mark(tmp_path, "C100-1x", 85, phase="after")
    assert "15%" in after["warning"] and "repeat" in after["warning"]


def test_pull(rig, tmp_path):
    bs.start(tmp_path, "B1")
    ids = [row(1, "pkg.s", T0 + 1), row(2, "pkg.g", T0 + 2), row(3, "com.edgecam.app", T0 + 3)]
    set_images(rig, ids)
    bs.identify(tmp_path)
    (rig / "date").write_text(f"{T0 + 1000}\n")
    bs.mark(tmp_path, "C100-1x", 100)
    rows = _three(T0 + 1010, 10)
    set_images(rig, ids + rows)
    for r in rows:
        put_photo(rig, r)
    (rig / "thermal_ls").write_text("2026-12-20_20-00-00.csv\nnotes.txt\n")
    csv = rig / "phone/sdcard/Android/data/com.edgecam.app/files/thermal/2026-12-20_20-00-00.csv"
    csv.parent.mkdir(parents=True)
    csv.write_text("elapsed_s,phase\n")
    doc = bs.pull(tmp_path)
    assert (tmp_path / "images" / "stock" / "IMG_10.jpg").is_file() and (tmp_path / "thermal" / csv.name).is_file()
    assert len(doc["images"]) == 9 == len(json.loads((tmp_path / "session.json").read_text())["images"])
    assert {i["setup"] for i in doc["images"]} == {"C100-1x"}
    assert all((tmp_path / i["file"]).is_file() for i in doc["images"])
    assert "pull\t/sdcard/DCIM/Camera/IMG_10.jpg" in (rig / "log").read_text()
    (tmp_path / doc["images"][0]["file"]).write_bytes(b"broken")
    bs.contact_sheet(tmp_path, tmp_path / "sheet.jpg", thumb=100)
    with Image.open(tmp_path / "sheet.jpg") as im:
        assert im.width >= 300
    (rig / "thermal_ls").unlink()  # no thermal folder on the phone
    assert len(bs.pull(tmp_path)["images"]) == 9


def test_adb_failure(rig, tmp_path):
    (rig / "date").unlink()
    with pytest.raises(bs.SessionError, match="adb"):
        bs.start(tmp_path, "B1")
    assert not (tmp_path / "session.json").exists()


def test_cli(rig, tmp_path):
    cli = [sys.executable, str(TOOLS / "bench_session.py")]
    out = ["--out", str(tmp_path / "s")]
    assert subprocess.run(cli + ["start", *out, "--session", "T"], capture_output=True).returncode == 0
    assert subprocess.run(cli + ["identify", *out], capture_output=True).returncode == 0
    r = subprocess.run(cli + ["mark", *out, "--setup", "T50", "--lux", "50"], capture_output=True, text=True)
    assert r.returncode == 0 and json.loads(r.stdout)["setup"] == "T50"
    r = subprocess.run(cli + ["mark", *out, "--setup", "NOPE", "--lux", "50"], capture_output=True, text=True)
    assert r.returncode == 1 and "NOPE" in r.stderr
    assert subprocess.run(cli + ["mark", *out], capture_output=True).returncode == 2

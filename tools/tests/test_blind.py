import csv
import json
import pathlib
import subprocess
import sys

import numpy as np
import pytest
from PIL import Image

TOOLS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from edgecam_tools import blind
from edgecam_tools.acutance import render_dead_leaves
from edgecam_tools.resample import bilinear
from test_chart import warp_chart

APPS = ("edgecam", "stock", "gcam")


def _session(folder, images):
    """images: (setup, app, n, array, save options)."""
    doc = {"session": "B3", "images": []}
    for setup, app, n, a, kw in images:
        rel = f"images/{app}/{setup}_{n}.jpg"
        (folder / rel).parent.mkdir(parents=True, exist_ok=True)
        Image.fromarray(a).save(folder / rel, quality=95, **kw)
        doc["images"].append({"setup": setup, "app": app, "n": n, "file": rel, "kind": "photo"})
    (folder / "session.json").write_text(json.dumps(doc))
    return folder


@pytest.fixture(scope="module")
def session(tmp_path_factory):
    scene = render_dead_leaves(400, 2, 50, values=np.arange(30, 220), seed=3)[:300]
    exif = Image.Exif()
    exif[0x0110] = "Secret Phone"
    images = []
    y, x = np.indices((300, 400), dtype=float)
    for k, setup in enumerate(("GHOST-PHOTO", "GHOST-NIGHT")):
        for app, scale, shift in (("edgecam", 1.0, 0), ("stock", 1.05, 4), ("gcam", 1.0, -6)):
            a = np.clip(bilinear(scene, (x - shift) / scale, y / scale, 128.0) + k, 0, 255)
            images.append((setup, app, 1, np.repeat(np.rint(a)[..., None], 3, axis=2).astype(np.uint8), {"exif": exif}))
    return _session(tmp_path_factory.mktemp("s"), images)


def _fill(folder, ghosts=lambda i: "", keep=lambda i: ""):
    with open(folder / "review.csv", newline="") as f:
        rows = list(csv.DictReader(f))
    with open(folder / "review.csv", "w", newline="") as f:
        w = csv.DictWriter(f, ["file", "ghosts", "keep"])
        w.writeheader()
        for i, r in enumerate(rows):
            w.writerow({"file": r["file"], "ghosts": ghosts(i), "keep": keep(i)})
    return rows


def test_blind_round_trip(session, tmp_path):
    out = tmp_path / "review"
    assert blind.prepare([session], ["GHOST-PHOTO", "GHOST-NIGHT"], out, seed=7) == out
    names = sorted(p.name for p in out.glob("*.jpg"))
    assert names == [f"r{i:03d}.jpg" for i in range(1, 7)] and sorted(p.name for p in out.iterdir()) == names + ["review.csv"]
    for name in names:
        with Image.open(out / name) as im:
            assert max(im.size) == 3000 and len(im.getexif()) == 0 and "icc_profile" not in im.info
        assert b"Secret Phone" not in (out / name).read_bytes()
    key = json.loads((tmp_path / "key.json").read_text())
    assert key["seed"] == 7 and set(key["images"]) == set(names)
    order = [(key["images"][n]["setup"], key["images"][n]["app"]) for n in names]
    assert order != sorted(order)
    assert all(v["region"] == "common" for v in key["images"].values())
    assert len(_fill(out, ghosts=str)) == 6
    got = blind.collect(out / "review.csv", tmp_path / "key.json")
    assert got["keep"] == {}
    for i, name in enumerate(names):
        k = key["images"][name]
        assert got["ghosts"][k["setup"]][k["app"]] == [i]


def test_crops_show_the_same_view(session, tmp_path):
    blind.prepare([session], ["GHOST-PHOTO"], tmp_path / "review", seed=1)
    views = [np.asarray(Image.open(p).convert("L").resize((300, 220)), dtype=float) for p in sorted((tmp_path / "review").glob("*.jpg"))]
    for v in views[1:]:
        assert np.corrcoef(v.ravel(), views[0].ravel())[0, 1] > 0.9


def test_keeper_crop_and_answers(tmp_path):
    img, _ = warp_chart(scale=0.2, t=(400, 300))
    chart = np.repeat(np.clip(img, 0, 255).astype(np.uint8)[..., None], 3, axis=2)
    grey = np.full((300, 400, 3), 128, np.uint8)
    s = _session(tmp_path / "s", [("KEEPER", "edgecam", 1, chart, {}), ("KEEPER", "stock", 1, grey, {})])
    blind.prepare([s], ["KEEPER"], tmp_path / "review", seed=0)
    key = json.loads((tmp_path / "key.json").read_text())["images"]
    by_app = {v["app"]: (n, v) for n, v in key.items()}
    assert by_app["edgecam"][1]["region"] == "chart" and by_app["stock"][1]["region"] == "full frame"
    with Image.open(tmp_path / "review" / by_app["edgecam"][0]) as im:
        assert im.width / im.height == pytest.approx(297 / 210, rel=0.05)
    _fill(tmp_path / "review")
    with pytest.raises(ValueError, match="r001.jpg"):
        blind.collect(tmp_path / "review" / "review.csv", tmp_path / "key.json")
    _fill(tmp_path / "review", keep=lambda i: "y" if i == 0 else "N")
    got = blind.collect(tmp_path / "review" / "review.csv", tmp_path / "key.json")
    assert got["ghosts"] == {} and got["keep"] == {key["r001.jpg"]["app"]: [True], key["r002.jpg"]["app"]: [False]}


def test_cli(session, tmp_path):
    cli = [sys.executable, str(TOOLS / "blind_review.py")]
    r = subprocess.run(cli + ["prepare", "--sessions", str(session), "--setups", "GHOST-PHOTO", "--out", str(tmp_path)],
                       capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    _fill(tmp_path / "review", ghosts=lambda i: "2")
    r = subprocess.run(cli + ["collect", "--csv", str(tmp_path / "review" / "review.csv"), "--key", str(tmp_path / "key.json"),
                              "--json", str(tmp_path / "r.json")], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    assert json.loads((tmp_path / "r.json").read_text())["ghosts"]["GHOST-PHOTO"] == {a: [2] for a in APPS}
    r = subprocess.run(cli + ["prepare", "--sessions", str(session), "--setups", "GHOST-PHOTO", "--out", str(tmp_path)],
                       capture_output=True, text=True)
    assert r.returncode == 1 and "exists" in r.stderr

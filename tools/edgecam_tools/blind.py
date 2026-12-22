"""The blind review of ghosting and keeper shots (M7 spec 7.9): anonymous crops, a key kept apart, and joining the answers."""
import csv
import json
from pathlib import Path

import numpy as np
from PIL import Image

from . import bench_image, chart, colour, shot_list
from .bench_register import common_region, fit_similar, locate_chart, map_mm

LONG_SIDE, JPEG_QUALITY = 3000, 95
CHART_MARGIN = 0.10
COLUMNS = ("file", "ghosts", "keep")


def _photos(sessions: list[Path], setups: list[str]) -> list[dict]:
    out = []
    for folder in map(Path, sessions):
        for item in json.loads((folder / "session.json").read_text()).get("images", []):
            if item["setup"] in setups and item.get("kind", "photo") == "photo":
                out.append({**item, "path": folder / item["file"], "session": folder.name})
    for setup in setups:
        if not any(p["setup"] == setup for p in out):
            raise ValueError(f"no photos of setup {setup} in the given sessions")
    return out


def _save(rgb: np.ndarray, space: str, path: Path) -> None:
    """Without EXIF or a colour profile, so wide-gamut pictures are converted to sRGB."""
    if space != "srgb":
        linear = colour.xyz_to_linear(colour.linear_to_xyz(colour.srgb_decode(rgb), space))
        rgb = colour.srgb_encode(np.clip(linear, 0, 1))
    img = Image.fromarray(np.rint(np.clip(rgb, 0, 1) * 255).astype(np.uint8))
    s = LONG_SIDE / max(img.size)
    img.resize((max(1, round(img.width * s)), max(1, round(img.height * s))), Image.Resampling.LANCZOS).save(path, "JPEG", quality=JPEG_QUALITY)


def _crop(rgb: np.ndarray, x0, y0, x1, y1) -> np.ndarray:
    x0, y0 = max(0, round(x0)), max(0, round(y0))
    return rgb[y0:min(rgb.shape[0], round(y1)), x0:min(rgb.shape[1], round(x1))]


def _chart_crop(img) -> tuple[np.ndarray, str]:
    fit = locate_chart(bench_image.luminance(img))
    if fit is None:
        return img.rgb, "full frame"
    w, h = chart.CHART_MM
    p = map_mm(fit, [(0, 0), (w, 0), (0, h), (w, h)])
    (x0, y0), (x1, y1) = p.min(axis=0), p.max(axis=0)
    mx, my = CHART_MARGIN * (x1 - x0), CHART_MARGIN * (y1 - y0)
    return _crop(img.rgb, x0 - mx, y0 - my, x1 + mx, y1 + my), "chart"


def _common_fits(photos: list[dict]) -> tuple[dict, tuple | None]:
    """({path: fit}, common region in the first EdgeCam photo's px) for the photos of one setup that share its view."""
    reference = next((p for p in photos if p["app"] == "edgecam"), photos[0])
    ref_y = bench_image.luminance(bench_image.load(reference["path"]))
    fits, shapes = {}, []
    for p in photos:
        y = bench_image.luminance(bench_image.load(p["path"]))
        fit = fit_similar(ref_y, y)
        if fit is not None:
            fits[p["path"]] = fit
            shapes.append((y.shape, fit))
    return fits, common_region(ref_y.shape, shapes) if shapes else None


def prepare(sessions: list[Path], setups: list[str], out: Path, seed: int) -> Path:
    """Fills the folder `out` with r001.jpg onward and review.csv; key.json goes beside the folder. A photo that cannot be matched to
    the others' view, or shows no chart, is given whole."""
    out = Path(out)
    key_path = out.parent / "key.json"
    if out.exists() or key_path.exists():
        raise ValueError(f"{out if out.exists() else key_path} already exists: a review is never overwritten")
    kinds = {s.id: s.metrics for s in shot_list.load()[1]}
    for setup in setups:
        if not {"ghosts", "keeper"} & set(kinds.get(setup, [])):
            raise ValueError(f"setup {setup} is not part of the blind review")
    photos = _photos(sessions, setups)
    common = {s: _common_fits([p for p in photos if p["setup"] == s]) for s in setups if "ghosts" in kinds[s]}
    out.mkdir(parents=True)
    names, images = [], {}
    for k, index in enumerate(np.random.default_rng(seed).permutation(len(photos)), 1):
        p = photos[index]
        img = bench_image.load(p["path"])
        kind = "ghosts" if p["setup"] in common else "keep"
        if kind == "keep":
            rgb, region = _chart_crop(img)
        else:
            fits, box = common[p["setup"]]
            fit = fits.get(p["path"])
            rgb, region = img.rgb, "full frame"
            if fit is not None:
                upright = rgb[::-1, ::-1] if fit.rotated180 else rgb
                rgb = _crop(upright, fit.scale * box[0] + fit.tx, fit.scale * box[1] + fit.ty, fit.scale * box[2] + fit.tx, fit.scale * box[3] + fit.ty)
                region = "common"
        name = f"r{k:03d}.jpg"
        _save(rgb, img.space, out / name)
        names.append(name)
        images[name] = {"setup": p["setup"], "app": p["app"], "n": p["n"], "session": p["session"], "file": p["file"], "kind": kind, "region": region}
    key_path.write_text(json.dumps({"schemaVersion": 1, "seed": seed, "images": images}, indent=2) + "\n")
    with open(out / "review.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(COLUMNS)
        w.writerows((n, "", "") for n in names)
    return out


def collect(review_csv: Path, key: Path) -> dict:
    """{"ghosts": {setup: {app: [count per shot]}}, "keep": {app: [kept?]}}, shots in the order they were taken."""
    images = json.loads(Path(key).read_text())["images"]
    with open(review_csv, newline="", encoding="utf-8-sig") as f:  # spreadsheet programs may add a byte order mark
        answers = {r["file"].strip(): r for r in csv.DictReader(f) if (r.get("file") or "").strip()}
    problems = [f"{n}: not in review.csv" for n in images if n not in answers] + [f"{n}: not in the key" for n in answers if n not in images]
    ghosts, keep = {}, {}
    for name, item in sorted(images.items(), key=lambda kv: (kv[1]["session"], kv[1]["n"], kv[0])):
        if name not in answers:
            continue
        if item["kind"] == "ghosts":
            value = (answers[name].get("ghosts") or "").strip()
            if not value.isdigit():
                problems.append(f"{name}: ghosts must be a count, not {value!r}")
                continue
            ghosts.setdefault(item["setup"], {}).setdefault(item["app"], []).append(int(value))
        else:
            value = (answers[name].get("keep") or "").strip().lower()
            if value not in ("y", "n"):
                problems.append(f"{name}: keep must be y or n, not {value!r}")
                continue
            keep.setdefault(item["app"], []).append(value == "y")
    if problems:
        raise ValueError("; ".join(sorted(problems)))
    return {"ghosts": ghosts, "keep": keep}

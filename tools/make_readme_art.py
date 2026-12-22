#!/usr/bin/env python3
"""Draw the README's icon, pipeline strip and charts as SVG, in light and dark: python tools/make_readme_art.py

The chart numbers are copied from the reports named beside them. Change them there first.
"""
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "docs" / "images"
FONT = "font-family=\"system-ui, -apple-system, 'Segoe UI', sans-serif\""
THEMES = {
    "light": {"ink": "#191919", "soft": "#666666", "grid": "#e7e7e7", "base": "#c2c2c2", "bar": "#257de0", "card": "#f6f7f9"},
    "dark": {"ink": "#efefef", "soft": "#9c9c9c", "grid": "#303030", "base": "#474747", "bar": "#338ced", "card": "#1b2129"},
}
# docs/reports/M2-evaluation.md, "Calibrated": the four flat bursts of 8 frames
NOISE = [("ISO 1600", 2.61), ("ISO 6400", 2.82), ("ISO 12800", 2.85), ("ISO 25600", 2.87)]
IDEAL = 2.83
# docs/reports/m4/device-night.md (native processing) and docs/reports/burst-modes.md (pipeline), one capture each
SECONDS = [("Astro, 12 frames", 2.657), ("Night, 6 frames", 6.047), ("Super Res, 8 frames", 9.180)]
STEPS = [("Capture", "RAW burst and gyro"), ("Align", "every tile, every frame"), ("Merge", "weighted by noise"),
         ("Finish", "colour and tone"), ("Save", "Ultra HDR JPEG")]


def svg(w: int, h: int, title: str, body: str) -> str:
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}" role="img" {FONT}>\n'
            f"<title>{title}</title>\n{body}\n</svg>\n")


def text(x, y, s, fill, size=14, anchor="start", weight=400) -> str:
    return f'<text x="{x}" y="{y}" fill="{fill}" font-size="{size}" text-anchor="{anchor}" font-weight="{weight}">{s}</text>'


def bars(title: str, subtitle: str, rows, top: float, ticks, unit: str, digits: int, t: dict, reference=None) -> str:
    """Horizontal bars from one baseline, each with its value at the tip."""
    w, x0, x1, y0, step, thick = 720, 164, 660, 92 if reference else 72, 40, 20
    h = y0 + step * len(rows) + 40
    end = y0 + step * len(rows)
    px = lambda v: x0 + (x1 - x0) * v / top
    out = [text(0, 20, title, t["ink"], 17, weight=600), text(0, 43, subtitle, t["soft"])]
    for v in ticks:
        out += [f'<path d="M{px(v):.1f} {y0 - 6}V{end}" stroke="{t["base"] if v == 0 else t["grid"]}"/>',
                text(f"{px(v):.1f}", end + 20, f"{v}{unit}", t["soft"], 13, "middle")]
    for i, (name, v) in enumerate(rows):
        y, r = y0 + i * step + (step - thick) / 2 - 3, 4
        out += [text(x0 - 12, y + 15, name, t["ink"], 14, "end"),
                f'<path d="M{x0} {y}H{px(v) - r:.1f}a{r} {r} 0 0 1 {r} {r}v{thick - 2 * r}a{r} {r} 0 0 1 -{r} {r}H{x0}z" fill="{t["bar"]}"/>',
                text(f"{px(max(v, reference[1] if reference else 0)) + 10:.1f}", y + 15, f"{v:.{digits}f}{unit}", t["ink"], 14, weight=600)]
    if reference:
        name, v = reference
        out += [f'<path d="M{px(v):.1f} {y0 - 6}V{end}" stroke="{t["soft"]}" stroke-width="1.5" stroke-dasharray="6 4"/>',
                text(f"{px(v):.1f}", y0 - 14, name, t["soft"], 13, "middle")]
    return svg(w, h, title, "\n".join(out))


def pipeline(t: dict) -> str:
    w, gap = 156, 15
    out = []
    for i, (name, what) in enumerate(STEPS):
        x = i * (w + gap)
        out += [f'<rect x="{x}" y="0" width="{w}" height="72" rx="10" fill="{t["card"]}"/>', text(x + 14, 31, name, t["ink"], 16, weight=600),
                text(x + 14, 53, what, t["soft"], 12)]
        if i:
            out.append(f'<path d="M{x - 10} 31l5 5l-5 5" fill="none" stroke="{t["soft"]}" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/>')
    return svg(len(STEPS) * (w + gap) - gap, 72, "Capture, align, merge, finish, save", "\n".join(out))


def icon() -> str:
    """The launcher icon, from its Android drawables."""
    drawable = ROOT / "app/src/main/res/drawable"
    background = re.search(r'android:color="(#\w+)"', (drawable / "icon_background.xml").read_text())[1]
    names = {"fillColor": "fill", "strokeColor": "stroke", "strokeWidth": "stroke-width", "pathData": "d"}
    paths = [{names[k]: v for k, v in re.findall(r'android:(\w+)="([^"]+)"', p)}
             for p in re.findall(r"<path ([^>]+)/>", (drawable / "icon_mark.xml").read_text())]
    body = "\n".join("<path " + " ".join(f'{k}="{v}"' for k, v in {"fill": "none", **p}.items()) + "/>" for p in paths)
    return ('<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="18 18 72 72" role="img">\n<title>EdgeCam</title>\n'
            f'<rect x="18" y="18" width="72" height="72" rx="17" fill="{background}"/>\n{body}\n</svg>\n')


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "icon.svg").write_text(icon())
    for name, t in THEMES.items():
        (OUT / f"pipeline-{name}.svg").write_text(pipeline(t))
        (OUT / f"noise-{name}.svg").write_text(bars(
            "Noise falls almost as far as theory allows", "How many times less noise after merging 8 RAW frames of a flat grey scene",
            NOISE, 3.5, (0, 1, 2, 3), "×", 2, t, (f"√8 = {IDEAL}×, ideal", IDEAL)))
        (OUT / f"time-{name}.svg").write_text(bars(
            "A photo is processed in 3 to 9 seconds", "Processing time on a motorola edge 70 at full output size, one capture per mode",
            SECONDS, 11, (0, 2, 4, 6, 8, 10), " s", 1, t))


if __name__ == "__main__":
    main()

"""Markdown and plots for the M1 calibration report (spec section 7.2). Renders the store document it is given."""
from pathlib import Path

import numpy as np

PROVISIONAL = "Provisional: fitted from the M0 probe bursts, not from a calibration run."


def _g(v):
    return f"{v:.3g}"


def _list(values):
    return ", ".join(_g(v) for v in values)


def noise_table(doc: dict) -> str:
    lines = ["| ISO | a (per channel) | b (per channel) | fit | halRatio | correlation factor |",
             "|---|---|---|---|---|---|"]
    for e in doc["noise"]["isos"]:
        hal = e.get("halRatio")
        lines.append(f"| {e['iso']} | {_list(e['a'])} | {_list(e['b'])} | {e['fitQuality']} | "
                     f"{'n/a' if hal is None else _g(hal)} | {_g(e['spatialCorrelationFactor'])} |")
    return "\n".join(lines)


def skipped_lines(doc: dict) -> list[str]:
    return [f"{s['item']}: {s['reason']}" for s in doc.get("skipped", [])]


def _img(plots_rel, name):
    return [f"![]({plots_rel}/{name})", ""] if plots_rel else []


def render(doc: dict, hot_pixels, plots_rel) -> str:
    out = ["# M1 calibration report", ""]
    if doc.get("source") == "m0-probe-bursts":
        out += [PROVISIONAL, ""]
    dev, sensor = doc["device"], doc["sensor"]
    out += ["## Source", "",
            f"- Source: {doc['source']}",
            f"- Runs: {', '.join(doc.get('runIds', [])) or 'none'}",
            f"- Device: {dev['model']}",
            f"- Build fingerprint: {dev['buildFingerprint']}",
            f"- Camera {doc['cameraId']}, {sensor['width']}x{sensor['height']} {sensor['cfa']}, "
            f"white level {sensor['whiteLevel']}, black level {_list(sensor['blackLevel'])}",
            f"- Created {doc['createdAt']} by {doc['toolVersion']}", ""]
    out += ["## Noise model", "", doc["noise"]["model"], "", noise_table(doc), ""]
    over = [str(e["iso"]) for e in doc["noise"]["isos"] if (e.get("halRatio") or 0) > 1]
    if over:
        out += [f"halRatio above 1 (ISO {', '.join(over)}) means the measured variance is at or above the HAL's noise "
                "profile at that ISO; on its own it does not show whether the HAL denoises.", ""]
    for e in doc["noise"]["isos"]:
        out += _img(plots_rel, f"noise_iso{e['iso']}.png")
    out += ["## Correlated noise", "", "| ISO | 8-bin shape |", "|---|---|"]
    for e in doc["noise"]["isos"]:
        out.append(f"| {e['iso']} | {_list(e['noiseShape'])} |")
    out += [""] + _img(plots_rel, "noise_shape.png")
    hp = doc["hotPixels"]
    out += ["## Hot pixels", ""]
    if hp["status"] == "measured":
        count = len(hot_pixels) if hot_pixels is not None else hp["count"]
        out += [f"- Count: {count}", f"- Detection threshold: {_g(hp['detectionSigma'])} sigma",
                f"- ISOs: {', '.join(str(i) for i in hp['isos'])}; longest exposure {hp['maxExposureNs']} ns", ""]
        out += _img(plots_rel, "hot_rates.png")
    else:
        out += [f"Status: {hp['status']}. {hp.get('reason') or ''}".strip(), ""]
    sh = doc["shading"]
    out += ["## Lens shading", ""]
    if sh["status"] == "measured":
        applied = sh.get("rawShadingApplied")
        if applied is None:
            decision = ("inconclusive: %s; gain map written but not applied"
                        % (sh.get("reason") or "RAW shading could not be decided"))
        elif applied:
            decision = "raw is shaded, no gain map needed"
        else:
            decision = "raw not shaded (corner/centre %s), gain map written" % _g(max(sh["rawCornerToCentre"]))
        out += [f"- Decision: {decision}",
                f"- Raw corner/centre: {_list(sh['rawCornerToCentre'])}",
                f"- HAL map corner/centre: {_list(sh['halMapCornerToCentre'])}",
                f"- Grid {sh['gridWidth']}x{sh['gridHeight']} at ISO {sh['iso']}", ""]
        out += _img(plots_rel, "shading_row.png")
    else:
        out += [f"Status: {sh['status']}. {sh.get('reason') or ''}".strip(), ""]
    hal = doc["halHotPixelCorrection"]
    out += ["## HAL hot pixel correction", "",
            f"- Verdict: {hal['verdict']}" + (f" ({hal['reason']})" if hal.get("reason") else ""),
            f"- Hot pixels seen with correction off: {hal['offCount']}, on: {hal['onCount']}", ""]
    out += ["## Skipped", ""]
    out += [f"- {ln}" for ln in skipped_lines(doc)] or ["Nothing skipped."]
    out.append("")
    return "\n".join(out)


def plots(doc: dict, hot_pixels, gains, out_dir: Path, binned: dict | None = None) -> list[Path]:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    paths = []

    def save(fig, name):
        p = out_dir / name
        fig.savefig(p, dpi=80)
        plt.close(fig)
        paths.append(p)

    for e in doc["noise"]["isos"]:
        fig, ax = plt.subplots(figsize=(5, 3.5))
        lo, hi = e["signalRangeDn"]
        s = np.linspace(lo, hi, 50)
        for ch in range(4):
            ax.plot(s, e["a"][ch] * s + e["b"][ch], label=f"ch{ch} fit")
        for ch, (bs, bv) in enumerate((binned or {}).get(e["iso"], [])):
            ax.plot(bs, bv, ".", ms=4, label=f"ch{ch} bins")
        ax.set(xlabel="signal (DN)", ylabel="variance (DN^2)", title=f"ISO {e['iso']} ({e['fitQuality']})")
        ax.legend(fontsize=6)
        save(fig, f"noise_iso{e['iso']}.png")

    fig, ax = plt.subplots(figsize=(5, 3.5))
    for e in doc["noise"]["isos"]:
        ax.plot(e["noiseShape"], marker="o", label=f"ISO {e['iso']}")
    ax.set(xlabel="radial bin", ylabel="relative noise", title="Correlated-noise shape")
    ax.legend(fontsize=6)
    save(fig, "noise_shape.png")

    fig, ax = plt.subplots(figsize=(5, 3.5))
    if hot_pixels is not None and len(hot_pixels):
        ax.hist(hot_pixels["rateDnPerS100"], bins=30)
    else:
        ax.text(0.5, 0.5, "no hot pixels", ha="center", transform=ax.transAxes)
    ax.set(xlabel="rate (DN/s at ISO 100)", ylabel="pixels", title="Hot pixel rates")
    save(fig, "hot_rates.png")

    fig, ax = plt.subplots(figsize=(5, 3.5))
    if gains is not None:
        row = gains[gains.shape[0] // 2]
        for ch in range(4):
            ax.plot(row[:, ch], marker="o", ms=3, label=f"ch{ch}")
        ax.legend(fontsize=6)
    else:
        ax.text(0.5, 0.5, "no gain map", ha="center", transform=ax.transAxes)
    ax.set(xlabel="grid column", ylabel="gain", title="Shading gain, centre row")
    save(fig, "shading_row.png")
    return paths

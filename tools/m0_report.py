"""m0_report.py <profile.json> [--stock <folder>] [--isp-crosscheck <file>] --out docs/reports/M0-report.md"""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import exif_baseline  # noqa: E402
from edgecam_tools import report  # noqa: E402


def roles_from(profile: dict) -> dict:
    """Role label from the advertised lens facing and focal length; the profile stores no role."""
    facing = {0: "front", 1: "back", 2: "external"}
    roles = {}
    for cid, cam in profile["cameras"].items():
        adv = cam.get("advertised", {})
        focal = adv.get("android.lens.info.availableFocalLengths")
        side = facing.get(adv.get("android.lens.facing"), "unknown facing")
        roles[cid] = f"{side}, focal length {focal[0]} mm" if isinstance(focal, list) and focal else side
    return roles


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("profile")
    ap.add_argument("--stock")
    ap.add_argument("--isp-crosscheck")
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    profile = json.loads(Path(args.profile).read_text())
    stock = exif_baseline.compare_with_reviews(exif_baseline.read_exposures(Path(args.stock))) if args.stock else None
    isp = json.loads(Path(args.isp_crosscheck).read_text()) if args.isp_crosscheck else None
    text = report.render(profile, roles_from(profile), stock, isp)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text)
    print(f"wrote {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

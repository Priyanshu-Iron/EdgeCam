"""m0_report.py <profile.json> [--overrides <profile_overrides.json>] [--stock <folder>] [--isp-crosscheck <file>]
--out docs/reports/M0-report.md

The pulled device_profile.json holds the phone's verdicts only. The PC verdicts in profile_overrides.json (--overrides,
by default the file of that name beside the profile when present) are merged as the app merges them: ignored when the
build fingerprint differs, otherwise same-named tests are replaced with source "pc"."""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import exif_baseline  # noqa: E402
from edgecam_tools import report  # noqa: E402
from edgecam_tools.overrides import merge_overrides  # noqa: E402


def roles_from(profile: dict) -> dict:
    """Port of CameraRoles.resolve: main = back camera with the largest sensor area, ultrawide = another back camera
    with the shortest focal length; anything else is labelled by facing."""
    facing_names = {0: "front", 1: "back", 2: "external"}
    cams = {cid: cam.get("advertised", {}) for cid, cam in profile["cameras"].items()}

    def area(adv):
        size = adv.get("android.sensor.info.physicalSize")
        return size[0] * size[1] if isinstance(size, list) and len(size) == 2 else 0.0

    def focal(adv):
        values = adv.get("android.lens.info.availableFocalLengths")
        return min(values) if isinstance(values, list) and values else float("inf")

    back = [c for c, adv in cams.items() if adv.get("android.lens.facing") == 1]
    roles = {c: facing_names.get(adv.get("android.lens.facing"), "unknown facing") for c, adv in cams.items()}
    if back:
        main = max(back, key=lambda c: area(cams[c]))
        roles[main] = "main"
        others = [c for c in back if c != main]
        if others:
            roles[min(others, key=lambda c: focal(cams[c]))] = "ultrawide"
    return roles


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("profile")
    ap.add_argument("--overrides", help="profile_overrides.json; default: the one beside the profile, if present")
    ap.add_argument("--stock")
    ap.add_argument("--isp-crosscheck")
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    profile = json.loads(Path(args.profile).read_text())
    overrides_path = Path(args.overrides) if args.overrides else Path(args.profile).with_name("profile_overrides.json")
    if args.overrides or overrides_path.exists():
        overrides = json.loads(overrides_path.read_text())
        if overrides.get("buildFingerprint") != profile.get("buildFingerprint"):
            print(f"ignored {overrides_path}: build fingerprint {overrides.get('buildFingerprint')!r} "
                  f"is not the profile's {profile.get('buildFingerprint')!r}")
        else:
            print(f"merged PC verdicts from {overrides_path}")
        profile = merge_overrides(profile, overrides)
    stock = None
    if args.stock:
        rows = exif_baseline.read_exposures(Path(args.stock))
        stock = dict(exif_baseline.compare_with_reviews(rows), photos=rows)
    isp = json.loads(Path(args.isp_crosscheck).read_text()) if args.isp_crosscheck else None
    text = report.render(profile, roles_from(profile), stock, isp)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text)
    print(f"wrote {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

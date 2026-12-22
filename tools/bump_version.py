"""Raise the app version: python tools/bump_version.py major|minor|patch. Adds an empty CHANGELOG.md section to fill in."""
from __future__ import annotations

import argparse
from pathlib import Path

from edgecam_tools.release import parse_version

ROOT = Path(__file__).resolve().parents[1]


def bump(name: str, part: str) -> tuple[str, int]:
    major, minor, patch = map(int, name.split("."))
    if part == "major":
        major, minor, patch = major + 1, 0, 0
    elif part == "minor":
        minor, patch = minor + 1, 0
    else:
        patch += 1
    if max(minor, patch) > 99:
        raise ValueError("minor and patch stop at 99, because VERSION_CODE has two digits for each")
    return f"{major}.{minor}.{patch}", major * 10000 + minor * 100 + patch


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("part", choices=["major", "minor", "patch"])
    file, log = ROOT / "version.properties", ROOT / "CHANGELOG.md"
    name, code = bump(parse_version(file)[0], parser.parse_args().part)
    file.write_text(f"VERSION_NAME={name}\nVERSION_CODE={code}\n", encoding="utf-8")
    title, _, rest = log.read_text(encoding="utf-8").partition("\n## ")
    log.write_text(f"{title}\n## {name}\n\n## {rest}", encoding="utf-8")
    print(f"{name} ({code}). Now describe it in CHANGELOG.md.")


if __name__ == "__main__":
    main()

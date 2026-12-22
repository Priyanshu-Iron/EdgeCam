"""Helpers shared by the release tools."""
from __future__ import annotations

from pathlib import Path


def parse_properties(path: Path) -> dict[str, str]:
    """Key=value lines of a .properties file; blank lines and # comments are skipped."""
    out: dict[str, str] = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            out[key.strip()] = value.strip()
    return out


def parse_version(path: Path) -> tuple[str, int]:
    """(VERSION_NAME, VERSION_CODE) of version.properties."""
    p = parse_properties(path)
    return p["VERSION_NAME"], int(p["VERSION_CODE"])


def changelog_section(text: str, version: str) -> str:
    """The body of the `## <version>` section, or "" when it is missing or empty."""
    lines = text.splitlines()
    try:
        start = lines.index(f"## {version}") + 1
    except ValueError:
        return ""
    end = next((i for i in range(start, len(lines)) if lines[i].startswith("## ")), len(lines))
    return "\n".join(lines[start:end]).strip()

"""Fail when git tracks a key file or a filled-in signing password. Values are never printed."""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

KEY_SUFFIXES = {".jks", ".p12", ".keystore", ".pem"}
PASSWORD = re.compile(rb"^[ \t]*(storePassword|keyPassword)[ \t]*=[ \t]*[^\s\"'$({]", re.MULTILINE)
# Build scripts assign variables to these names; only a quoted literal is a password there.
PASSWORD_LITERAL = re.compile(rb"(storePassword|keyPassword)[ \t]*=[ \t]*[\"'][^\"'$]")
CODE_SUFFIXES = {".kts", ".kt", ".gradle"}
PRIVATE_KEY = re.compile(rb"^-----BEGIN [A-Z ]*PRIVATE KEY-----", re.MULTILINE)
# Tests build throwaway examples of the very things this looks for.
CONTENT_EXEMPT = ("tools/tests/", "docs/superpowers/")


def findings(repo: Path) -> list[str]:
    names = subprocess.run(["git", "-C", str(repo), "ls-files", "-z"], check=True, capture_output=True).stdout
    out = []
    for name in filter(None, names.decode("utf-8").split("\0")):
        path = repo / name
        if path.suffix.lower() in KEY_SUFFIXES or path.name == "keystore.properties":
            out.append(f"{name}: key material must not be tracked")
            continue
        if name.startswith(CONTENT_EXEMPT) or not path.is_file():
            continue
        data = path.read_bytes()
        password = PASSWORD_LITERAL if path.suffix in CODE_SUFFIXES else PASSWORD
        for pattern, what in ((password, "signing password"), (PRIVATE_KEY, "private key")):
            m = pattern.search(data)
            if m:
                out.append(f"{name}:{data.count(b'\n', 0, m.start()) + 1}: {what}")
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[1])
    found = findings(parser.parse_args().repo)
    for f in found:
        print(f)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())

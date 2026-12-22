"""Check a release APK: arm64 only, not debuggable, right version, and which key signed it. Prints JSON; exit 1 on findings."""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

from edgecam_tools.release import parse_version

ROOT = Path(__file__).resolve().parents[1]


def native_libs(names: list[str]) -> list[str]:
    return sorted(n for n in names if re.fullmatch(r"lib/[^/]+/[^/]+\.so", n))


def parse_badging(text: str) -> dict:
    m = re.search(r"package: name='([^']*)' versionCode='(\d+)' versionName='([^']*)'", text)
    if not m:
        raise ValueError("aapt2 output has no package line")
    return {"package": m[1], "version_code": int(m[2]), "version_name": m[3], "debuggable": "application-debuggable" in text}


def parse_signer(text: str) -> dict:
    digest = re.search(r"certificate SHA-256 digest: ([0-9a-f]{64})", text)
    dn = re.search(r"certificate DN: (.*)", text)
    return {"signer_sha256": digest and digest[1], "signer_is_debug": bool(dn and "CN=Android Debug" in dn[1])}


def audit(info: dict, version: tuple[str, int], expect_signed: bool) -> list[str]:
    out = [f"other ABI: {a}" for a in info["abis"] if a != "arm64-v8a"]
    if "lib/arm64-v8a/libedgecam_jni.so" not in info["native_libs"]:
        out.append("libedgecam_jni.so is missing")
    if info["debuggable"]:
        out.append("the APK is debuggable")
    if (info["version_name"], info["version_code"]) != version:
        out.append(f"version {info['version_name']} ({info['version_code']}) is not {version[0]} ({version[1]})")
    if not info["signer_sha256"]:
        out.append("no signing certificate")
    elif expect_signed and info["signer_is_debug"]:
        out.append("signed with the Android debug key")
    return out


def _tool(name: str) -> str:
    dirs = (Path(os.environ["ANDROID_HOME"]) / "build-tools").iterdir()
    newest = max(dirs, key=lambda d: [int(x) for x in re.findall(r"\d+", d.name)])
    return str(newest / name)


def _run(*cmd: str) -> str:
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode:
        sys.exit(f"{Path(cmd[0]).name} failed: {r.stderr.strip()}")
    return r.stdout


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--expect-signed", action="store_true", help="the debug key is a finding")
    parser.add_argument("--version-file", type=Path, default=ROOT / "version.properties")
    args = parser.parse_args()
    with zipfile.ZipFile(args.apk) as z:
        libs = native_libs(z.namelist())
    info = {"native_libs": libs, "abis": sorted({n.split("/")[1] for n in libs}),
            **parse_badging(_run(_tool("aapt2"), "dump", "badging", str(args.apk))),
            **parse_signer(_run(_tool("apksigner"), "verify", "--print-certs", str(args.apk)))}
    info["findings"] = audit(info, parse_version(args.version_file), args.expect_signed)
    print(json.dumps(info, indent=2))
    return 1 if info["findings"] else 0


if __name__ == "__main__":
    sys.exit(main())

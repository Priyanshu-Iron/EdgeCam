"""Check that R8 keeps every app class the JNI code resolves by name."""
from __future__ import annotations

import argparse
import fnmatch
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# The platform's own classes are never renamed.
PLATFORM = ("java.", "javax.", "android.", "dalvik.")


def _unmangle(name: str) -> str:
    out = re.sub(r"_0([0-9a-f]{4})", lambda m: chr(int(m[1], 16)), name)
    return out.replace("_1", "\0").replace("_", ".").replace("\0", "_")


def jni_classes(cpp: str) -> set[str]:
    """App classes named by FindClass or by a Java_<class>_<method> function."""
    names = {m.replace("/", ".") for m in re.findall(r'FindClass\(\s*"([^"]+)"', cpp)}
    for symbol in re.findall(r"\bJava_(\w+)\s*\(", cpp):
        names.add(_unmangle(symbol.split("__")[0]).rpartition(".")[0])
    return {n for n in names if not n.startswith(PLATFORM)}


def kept_patterns(rules: str) -> list[str]:
    rules = re.sub(r"#.*", "", rules)
    return re.findall(r"-keep\s+class\s+([\w.*$]+)", rules)


def missing(cpp: str, rules: str) -> list[str]:
    patterns = kept_patterns(rules)
    return sorted(c for c in jni_classes(cpp) if not any(fnmatch.fnmatchcase(c, p) for p in patterns))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cpp", type=Path, default=ROOT / "pipeline/jni/jni_entry.cpp")
    parser.add_argument("--rules", type=Path, default=ROOT / "app/proguard-rules.pro")
    parser.add_argument("--print", action="store_true", help="print the keep rules the C++ needs")
    args = parser.parse_args()
    cpp = args.cpp.read_text(encoding="utf-8")
    if args.print:
        print("\n".join(f"-keep class {c} {{ *; }}" for c in sorted(jni_classes(cpp))))
        return 0
    lost = missing(cpp, args.rules.read_text(encoding="utf-8"))
    for c in lost:
        print(f"no keep rule for {c}")
    return 1 if lost else 0


if __name__ == "__main__":
    sys.exit(main())

import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from edgecam_tools.release import parse_version

ROOT = Path(__file__).resolve().parents[2]


def test_code_follows_name():
    name, code = parse_version(ROOT / "version.properties")
    assert re.fullmatch(r"\d+\.\d+\.\d+", name)
    major, minor, patch = map(int, name.split("."))
    assert code == major * 10000 + minor * 100 + patch


def test_gradle_reads_the_file():
    text = (ROOT / "app/build.gradle.kts").read_text()
    assert "version.properties" in text
    assert not re.search(r'versionCode\s*=\s*\d|versionName\s*=\s*"', text)

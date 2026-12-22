"""The workflow stays free of secrets and runs only tools/ci.sh; the release runs the same checks."""
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/ci.yml").read_text()
CI = (ROOT / "tools/ci.sh").read_text()


def test_workflow_is_read_only_and_has_no_secrets():
    assert re.search(r"^permissions:\n  contents: read\n(?=\S)", WORKFLOW, re.M) and WORKFLOW.count("permissions:") == 1
    assert "secrets." not in WORKFLOW and "GITHUB_TOKEN" not in WORKFLOW and "pull_request_target" not in WORKFLOW


def test_workflow_runs_only_known_steps():
    assert set(re.findall(r"uses: ([^@\s]+)@", WORKFLOW)) == {"actions/checkout", "actions/setup-java", "actions/setup-python"}
    assert re.findall(r"run: (.+)", WORKFLOW) == ["brew install halide cmake ninja", "python -m pip install -r tools/requirements.txt", "tools/ci.sh"]
    assert re.search(r"runs-on: macos-\d+", WORKFLOW)


def test_ci_script_runs_every_suite():
    assert subprocess.run(["bash", "-n", str(ROOT / "tools/ci.sh")]).returncode == 0
    for command in ("check_no_secrets.py", "check_jni_keep.py", "gradlew --parallel test", "pytest tools/tests ", "test_calibrate.py -q", "gradle.log\" 2>&1 && python -m pytest tools/tests/test_cross_readers.py", "ctest --preset host -L unit"):
        assert command in CI
    assert "assembleRelease" not in CI


def test_release_and_install_use_the_shared_files():
    assert "tools/ci.sh" in (ROOT / "tools/release.sh").read_text()
    assert "/requirements.txt" in (ROOT / "tools/install-toolchain.sh").read_text()

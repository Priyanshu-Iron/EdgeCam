#!/usr/bin/env bash
# Every check that needs no phone, no signing key and no captured data. GitHub Actions and tools/release.sh both run this file.
# Usage: tools/ci.sh
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [ -d "${EDGECAM_TOOLS:-$HOME/EdgeCamTools}" ]; then
  source tools/env.sh
else  # a GitHub runner: Java, the Android SDK and Python are already set up, Halide comes from Homebrew
  HALIDE_ROOT="$(brew --prefix halide)"; export HALIDE_ROOT CMAKE_PREFIX_PATH="$HALIDE_ROOT"
fi

python tools/check_no_secrets.py
python tools/check_jni_keep.py
logs="$(mktemp -d)"; echo "Test logs: $logs"
# Built first: Gradle and a Python test both use this folder, and a fresh checkout breaks when they configure it at once.
( cd pipeline && cmake --preset host && cmake --build --preset host ) >"$logs/build.log" 2>&1 || { tail -n 60 "$logs/build.log"; echo "ci: build failed" >&2; exit 1; }
# The suites are independent from here.
# test_cross_readers.py starts Gradle in the same folders, so it waits for the main Gradle run.
( ./gradlew --parallel test >"$logs/gradle.log" 2>&1 && python -m pytest tools/tests/test_cross_readers.py -q >"$logs/readers.log" 2>&1 ) & jvm=$!
( cd pipeline && ctest --preset host -L unit -j4 --output-on-failure ) >"$logs/native.log" 2>&1 & cpp=$!
# The calibration tests take most of the Python time, so they run beside the rest.
EDGECAM_SKIP_GRADLE=1 python -m pytest tools/tests -q --ignore=tools/tests/test_calibrate.py --ignore=tools/tests/test_cross_readers.py >"$logs/python.log" 2>&1 & py=$!
python -m pytest tools/tests/test_calibrate.py -q >"$logs/calibrate.log" 2>&1 & cal=$!
failed=0; for pid in $jvm $cpp $py $cal; do wait "$pid" || failed=1; done
[ "$failed" = 0 ] || { tail -n 60 "$logs"/*.log; echo "ci: tests failed" >&2; exit 1; }
grep -h -E "passed|tests passed" "$logs/python.log" "$logs/readers.log" "$logs/calibrate.log" "$logs/native.log"

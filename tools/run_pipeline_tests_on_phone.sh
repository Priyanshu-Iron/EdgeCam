#!/usr/bin/env bash
# Run the pipeline unit tests on the phone (arm64). Needs adb on PATH (source tools/env.sh) and the android-arm64 build:
#   cd pipeline && cmake --build --preset host && cmake --preset android-arm64 && cmake --build --preset android-arm64
# Usage: tools/run_pipeline_tests_on_phone.sh [--build-dir DIR] [extra gtest args...]
# Pushes pipeline_tests and testdata/ to /data/local/tmp/edgecam/ and exits with the test run's status.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(dirname "$HERE")"
BUILD="$ROOT/pipeline/build/android-arm64"
while [ $# -gt 0 ]; do
  case "$1" in
    --build-dir) BUILD="${2:?--build-dir needs a folder}"; shift 2 ;;
    *) break ;;
  esac
done
REMOTE=/data/local/tmp/edgecam
BIN="$BUILD/tests/pipeline_tests"
FIXTURE="$ROOT/testdata/calibration_v1"
[ -f "$BIN" ] || { echo "missing $BIN: build the android-arm64 preset first" >&2; exit 2; }
[ -d "$FIXTURE" ] || { echo "missing $FIXTURE" >&2; exit 2; }
command -v adb >/dev/null || { echo "adb not on PATH: source tools/env.sh" >&2; exit 2; }

# The build links the NDK's static C++ runtime (NEEDED: libdl, liblog, libm, libc only), so no libc++_shared.so is pushed.
# Any other NEEDED library of the binary would be pushed here.
adb shell "rm -rf $REMOTE && mkdir -p $REMOTE/testdata" >/dev/null
adb push "$BIN" "$REMOTE/pipeline_tests" >/dev/null
adb push "$FIXTURE" "$REMOTE/testdata/" >/dev/null
adb shell "chmod 755 $REMOTE/pipeline_tests" >/dev/null
# RealData* (RealData, RealDataCli, RealDataCalibration) need real bursts, Cli.* needs the host-built CLI binary path; none run on the phone.
FILTER='-RealData*:Cli.*'
set +e
# Exit status travels in a marker line because older adb shells do not forward it.
OUT="$(adb shell "cd $REMOTE && EDGECAM_TESTDATA=$REMOTE/testdata ./pipeline_tests --gtest_filter='$FILTER' $*; echo EDGECAM_EXIT=\$?" | tr -d '\r')"
set -e
printf '%s\n' "$OUT" | grep -v '^EDGECAM_EXIT='
CODE="$(printf '%s\n' "$OUT" | sed -n 's/^EDGECAM_EXIT=//p' | tail -n 1)"
[ -n "$CODE" ] || { echo "no exit status from the phone (adb failure?)" >&2; exit 1; }
exit "$CODE"

#!/usr/bin/env bash
# Run the pipeline unit tests on the phone (arm64). Needs adb on PATH (source tools/env.sh) and the android-arm64 build:
#   cd pipeline && cmake --build --preset host && cmake --preset android-arm64 && cmake --build --preset android-arm64
# Usage: tools/run_pipeline_tests_on_phone.sh [--build-dir DIR] [extra gtest args...]
# Pushes pipeline_tests and testdata/ to /data/local/tmp/edgecam/ and exits with the test run's status.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(dirname "$HERE")"
BUILD="$ROOT/pipeline/build/android-arm64"
SERIAL=""
# Exit codes: 2 usage or missing build output, 3 adb or device unavailable, 4 no exit status came back, else the tests' status.
while [ $# -gt 0 ]; do
  case "$1" in
    --build-dir) BUILD="${2:?--build-dir needs a folder}"; shift 2 ;;
    -s) SERIAL="${2:?-s needs a device serial}"; shift 2 ;;
    --) shift; break ;;
    *) break ;;
  esac
done
for a in "$@"; do
  case "$a" in
    --gtest_filter*) echo "--gtest_filter is fixed by this script (-RealData*:Cli.*); it cannot be overridden" >&2; exit 2 ;;
  esac
done
REMOTE=/data/local/tmp/edgecam
BIN="$BUILD/tests/pipeline_tests"
FIXTURE="$ROOT/testdata/calibration_v1"
[ -f "$BIN" ] || { echo "missing $BIN: build the android-arm64 preset first" >&2; exit 2; }
[ -d "$FIXTURE" ] || { echo "missing $FIXTURE" >&2; exit 2; }
command -v adb >/dev/null || { echo "adb not on PATH: source tools/env.sh" >&2; exit 3; }

ADB=(adb)
[ -n "$SERIAL" ] && ADB=(adb -s "$SERIAL")  # without -s, adb honours ANDROID_SERIAL itself
STATE="$("${ADB[@]}" get-state 2>&1)" || { echo "no usable device (adb get-state: $STATE)" >&2; exit 3; }
[ "$(printf '%s' "$STATE" | tr -d '\r\n')" = device ] || { echo "device not ready (state: $STATE)" >&2; exit 3; }

# Single-quote a word for the phone's shell.
shq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }
EXTRA=""
for a in "$@"; do EXTRA="$EXTRA $(shq "$a")"; done

# The build links the NDK's static C++ runtime (NEEDED: libdl, liblog, libm, libc only), so no libc++_shared.so is pushed.
"${ADB[@]}" shell "rm -rf $REMOTE && mkdir -p $REMOTE/testdata" >/dev/null || exit 3
"${ADB[@]}" push "$BIN" "$REMOTE/pipeline_tests" >/dev/null || exit 3
"${ADB[@]}" push "$FIXTURE" "$REMOTE/testdata/" >/dev/null || exit 3
"${ADB[@]}" shell "chmod 755 $REMOTE/pipeline_tests" >/dev/null || exit 3
# RealData* (RealData, RealDataCli, RealDataCalibration) need real bursts, Cli.* needs the host-built CLI binary; none run on the phone.
FILTER='-RealData*:Cli.*'
# adb shell may not forward the exit status, so it travels in a marker line (after an empty echo so it starts a line).
set +e
OUT="$("${ADB[@]}" shell "cd $REMOTE && EDGECAM_TESTDATA=$REMOTE/testdata ./pipeline_tests --gtest_filter='$FILTER'$EXTRA; rc=\$?; echo; echo EDGECAM_EXIT=\$rc" | tr -d '\r')"
set -e
printf '%s\n' "$OUT" | grep -v '^EDGECAM_EXIT=' || true
CODE="$(printf '%s\n' "$OUT" | sed -n 's/^EDGECAM_EXIT=\([0-9][0-9]*\)$/\1/p' | tail -n 1)"
[ -n "$CODE" ] || { echo "no exit status from the phone (adb failure?)" >&2; exit 4; }
exit "$CODE"

#!/usr/bin/env bash
# Pull EdgeCam data from the phone, or push profile overrides. Needs: source tools/env.sh (EDGECAM_DATA, adb on PATH).
# Usage: tools/pull.sh [--bursts] [--profile] [--stock N] [--push-overrides FILE]
#                      [--calibration-runs [--delete-pulled-runs]] [--push-calibration DIR] [--pull-calibration]
#                      [--jobs] [--photos]
# --jobs pulls files/jobs/*.json, pulling a present record again while its state is not done or failed.
# --photos pulls /sdcard/Pictures/EdgeCam; EDGECAM_PICTURES overrides that phone folder (used by the tests).
# Access mode comes from the "# ADB_FILES_ACCESS: direct|run-as" comment on the first line of tools/env.sh.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
: "${EDGECAM_DATA:?source tools/env.sh first}"
PKG=com.edgecam.app
FILES=/sdcard/Android/data/$PKG/files
MODE="$(head -n 1 "$HERE/env.sh" | sed -n 's/^# ADB_FILES_ACCESS: *\([a-z-]*\).*/\1/p')"
case "$MODE" in direct|run-as) ;; *) echo "tools/env.sh first line must be '# ADB_FILES_ACCESS: direct' or 'run-as'" >&2; exit 2 ;; esac

BURSTS=0 PROFILE=0 STOCK=0 OVERRIDES="" CALRUNS=0 DELPULLED=0 PUSHCAL="" PULLCAL=0 JOBS=0 PHOTOS=0
while [ $# -gt 0 ]; do
  case "$1" in
    --bursts) BURSTS=1 ;;
    --profile) PROFILE=1 ;;
    --stock) STOCK="${2:?--stock needs a count}"; shift ;;
    --push-overrides) OVERRIDES="${2:?--push-overrides needs a file}"; shift ;;
    --calibration-runs) CALRUNS=1 ;;
    --delete-pulled-runs) DELPULLED=1 ;;
    --push-calibration) PUSHCAL="${2:?--push-calibration needs a store camera folder}"; shift ;;
    --pull-calibration) PULLCAL=1 ;;
    --jobs) JOBS=1 ;;
    --photos) PHOTOS=1 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift
done
if [ "$BURSTS" = 0 ] && [ "$PROFILE" = 0 ] && [ "$STOCK" = 0 ] && [ -z "$OVERRIDES" ] && [ "$CALRUNS" = 0 ] && [ -z "$PUSHCAL" ] && [ "$PULLCAL" = 0 ] && [ "$JOBS" = 0 ] && [ "$PHOTOS" = 0 ]; then
  echo "nothing to do: use --bursts, --profile, --stock N, --push-overrides FILE, --calibration-runs, --push-calibration DIR, --pull-calibration, --jobs or --photos" >&2
  exit 2
fi
[ "$DELPULLED" = 1 ] && [ "$CALRUNS" = 0 ] && { echo "--delete-pulled-runs needs --calibration-runs" >&2; exit 2; }

if [ "$BURSTS" = 1 ]; then
  mkdir -p "$EDGECAM_DATA/bursts"
  if [ "$MODE" = direct ]; then
    for name in $(adb shell "ls $FILES/bursts" | tr -d '\r'); do
      if [ -d "$EDGECAM_DATA/bursts/$name" ]; then echo "skip $name (present)"; continue; fi
      echo "pull $name"
      adb pull "$FILES/bursts/$name" "$EDGECAM_DATA/bursts/" >/dev/null
    done
  else
    for name in $(adb shell "run-as $PKG ls files/bursts" | tr -d '\r'); do
      if [ -d "$EDGECAM_DATA/bursts/$name" ]; then echo "skip $name (present)"; continue; fi
      echo "pull $name"
      adb exec-out "run-as $PKG tar -c -C files/bursts $name" | tar -x -C "$EDGECAM_DATA/bursts"
    done
  fi
fi

if [ "$PROFILE" = 1 ]; then
  mkdir -p "$EDGECAM_DATA/profile"
  if [ "$MODE" = direct ]; then
    adb pull "$FILES/device_profile.json" "$EDGECAM_DATA/profile/" >/dev/null
  else
    adb exec-out "run-as $PKG cat files/device_profile.json" > "$EDGECAM_DATA/profile/device_profile.json"
  fi
  echo "profile -> $EDGECAM_DATA/profile/device_profile.json"
fi

if [ "$STOCK" != 0 ]; then
  mkdir -p "$EDGECAM_DATA/stock"
  for name in $(adb shell "ls -t /sdcard/DCIM/Camera" | tr -d '\r' | head -n "$STOCK"); do
    adb pull "/sdcard/DCIM/Camera/$name" "$EDGECAM_DATA/stock/" >/dev/null
    echo "stock $name"
  done
fi

if [ -n "$OVERRIDES" ]; then
  [ -f "$OVERRIDES" ] || { echo "no such file: $OVERRIDES" >&2; exit 2; }
  if [ "$MODE" = direct ]; then
    adb push "$OVERRIDES" "$FILES/profile_overrides.json" >/dev/null
  else
    adb push "$OVERRIDES" /data/local/tmp/profile_overrides.json >/dev/null
    adb shell "run-as $PKG cp /data/local/tmp/profile_overrides.json files/profile_overrides.json"
    adb shell rm /data/local/tmp/profile_overrides.json
  fi
  echo "pushed overrides"
fi

# Run a command on the phone's app folder (relative to files/ in run-as mode, absolute under $FILES in direct mode).
phone_sh() {
  if [ "$MODE" = direct ]; then adb shell "$1" | tr -d '\r'; else adb shell "run-as $PKG $1" | tr -d '\r'; fi
}
rel() { if [ "$MODE" = direct ]; then echo "$FILES/$1"; else echo "files/$1"; fi; }
# Copy phone folder $1 (under files/) into local directory $2, keeping its name.
pull_dir() {
  mkdir -p "$2"
  if [ "$MODE" = direct ]; then
    adb pull "$FILES/$1" "$2/" >/dev/null
  else
    adb exec-out "run-as $PKG tar -c -C files/$(dirname "$1") $(basename "$1")" | tar -x -C "$2"
  fi
}
phone_count() { phone_sh "find $(rel "$1") -type f | wc -l" | tr -d ' '; }
phone_bytes() { phone_sh "find $(rel "$1") -type f -exec stat -c %s {} +" | awk '{ s += $1 } END { print s + 0 }'; }
local_count() { find "$1" -type f | wc -l | tr -d ' '; }
local_bytes() { find "$1" -type f | while IFS= read -r f; do wc -c < "$f"; done | awk '{ s += $1 } END { print s + 0 }'; }

if [ "$CALRUNS" = 1 ]; then
  RUNS="$EDGECAM_DATA/calibration/runs"
  mkdir -p "$RUNS"
  # Assigned first so an adb failure stops the script instead of looking like "no runs".
  NAMES="$(phone_sh "ls $(rel calibration/runs)")"
  # A run is pulled into $RUNS/.partial/<id> and moved into place only once adb finishes, so an interrupted pull never
  # leaves a folder that looks complete. A run present locally is pulled again when its file count or byte total
  # differs from the phone's (a stale copy from before Continue, or one pulled while the session was still running).
  STAGE="$RUNS/.partial"
  for name in $NAMES; do
    pc="$(phone_count "calibration/runs/$name")" pb="$(phone_bytes "calibration/runs/$name")"
    fetch=1
    if [ -d "$RUNS/$name" ]; then
      lc="$(local_count "$RUNS/$name")" lb="$(local_bytes "$RUNS/$name")"
      if [ "$pc" -eq "$lc" ] && [ "$pb" -eq "$lb" ]; then
        echo "skip $name (present)"; fetch=0
      else
        echo "refresh $name (phone $pc files $pb bytes, local $lc files $lb bytes)"
      fi
    else
      echo "pull $name"
    fi
    if [ "$fetch" = 1 ]; then
      rm -rf "${STAGE:?}/$name"
      pull_dir "calibration/runs/$name" "$STAGE"
      rm -rf "${RUNS:?}/$name"
      mv "$STAGE/$name" "$RUNS/$name"
      rmdir "$STAGE" 2>/dev/null || true
    fi
    if [ "$DELPULLED" = 1 ]; then
      # Counted again: the phone may have written more since the listing.
      pc="$(phone_count "calibration/runs/$name")" pb="$(phone_bytes "calibration/runs/$name")"
      lc="$(local_count "$RUNS/$name")" lb="$(local_bytes "$RUNS/$name")"
      if [ "$pc" -eq "$lc" ] && [ "$pb" -eq "$lb" ]; then
        phone_sh "rm -r $(rel "calibration/runs/$name")"
        echo "deleted $name on the phone ($lc files, $lb bytes)"
      else
        echo "kept $name: size differs (phone $pc files $pb bytes, local $lc files $lb bytes)"
      fi
    fi
  done
fi

if [ "$PULLCAL" = 1 ]; then
  TMP="$(mktemp -d)"
  trap 'rm -rf "$TMP"' EXIT
  pull_dir calibration/store "$TMP"
  rm -rf "$EDGECAM_DATA/calibration/phone-store"
  mkdir -p "$EDGECAM_DATA/calibration"
  mv "$TMP/store" "$EDGECAM_DATA/calibration/phone-store"
  echo "calibration store -> $EDGECAM_DATA/calibration/phone-store"
fi

if [ -n "$PUSHCAL" ]; then
  [ -d "$PUSHCAL" ] || { echo "no such folder: $PUSHCAL" >&2; exit 2; }
  PYTOOLS="$HERE"
  if ! PROBLEMS="$(python -c 'import sys; sys.path.insert(0, sys.argv[1]); from edgecam_tools import calib_store
probs = calib_store.validate(sys.argv[2])
print("\n".join(probs)); sys.exit(1 if probs else 0)' "$PYTOOLS" "$PUSHCAL")"; then
    echo "not pushing $PUSHCAL:" >&2
    echo "$PROBLEMS" >&2
    exit 2
  fi
  CAMID="$(python -c 'import json, sys; print(json.load(open(sys.argv[1] + "/calibration.json"))["cameraId"])' "$PUSHCAL")"
  case "$CAMID" in ""|*[!A-Za-z0-9_-]*) echo "bad cameraId '$CAMID' in $PUSHCAL/calibration.json" >&2; exit 2 ;; esac
  if [ "$MODE" = direct ]; then
    adb shell "mkdir -p $FILES/calibration/incoming/$CAMID"
    adb push "$PUSHCAL/." "$FILES/calibration/incoming/$CAMID/" >/dev/null
  else
    adb shell "rm -rf /data/local/tmp/calib_incoming && mkdir -p /data/local/tmp/calib_incoming"
    adb push "$PUSHCAL/." /data/local/tmp/calib_incoming/ >/dev/null
    adb shell "run-as $PKG mkdir -p files/calibration/incoming/$CAMID && run-as $PKG cp -r /data/local/tmp/calib_incoming/. files/calibration/incoming/$CAMID/"
    adb shell rm -r /data/local/tmp/calib_incoming
  fi
  echo "pushed calibration for camera $CAMID; open the Calibrate tab to import it"
fi

# A local job record is final only in state done or failed; a record pulled while queued or running is pulled again.
job_is_terminal() {
  python -c 'import json, sys
try:
    sys.exit(0 if json.load(open(sys.argv[1])).get("state") in ("done", "failed") else 1)
except Exception:
    sys.exit(1)' "$1"
}

if [ "$JOBS" = 1 ]; then
  mkdir -p "$EDGECAM_DATA/jobs"
  # Assigned first so an adb failure stops the script instead of looking like "no jobs".
  NAMES="$(phone_sh "ls $(rel jobs)")"
  for name in $NAMES; do
    case "$name" in *.json) ;; *) continue ;; esac
    DEST="$EDGECAM_DATA/jobs/$name" PART="$EDGECAM_DATA/jobs/.$name.partial"
    if [ -f "$DEST" ] && job_is_terminal "$DEST"; then echo "skip $name (present)"; continue; fi
    if [ -f "$DEST" ]; then echo "refresh $name (local record not terminal)"; else echo "pull $name"; fi
    rm -f "$PART"
    if [ "$MODE" = direct ]; then
      adb pull "$FILES/jobs/$name" "$PART" >/dev/null
    else
      adb exec-out "run-as $PKG cat files/jobs/$name" > "$PART"
      # exec-out may not report the remote exit status, so a short or empty file is caught by size.
      want="$(phone_sh "stat -c %s $(rel "jobs/$name")" | tr -d ' ')"
      got="$(wc -c < "$PART" | tr -d ' ')"
      if [ -z "$want" ] || [ "$want" != "$got" ]; then
        rm -f "$PART"
        echo "pull of $name failed: phone ${want:-unknown} bytes, got $got" >&2
        exit 1
      fi
    fi
    mv "$PART" "$DEST"
  done
fi

if [ "$PHOTOS" = 1 ]; then
  PICS="${EDGECAM_PICTURES:-/sdcard/Pictures/EdgeCam}"
  mkdir -p "$EDGECAM_DATA/photos"
  adb pull "$PICS" "$EDGECAM_DATA/photos/" >/dev/null
  echo "photos -> $EDGECAM_DATA/photos/$(basename "$PICS")"
fi

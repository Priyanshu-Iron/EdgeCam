#!/usr/bin/env bash
# Pull EdgeCam data from the phone, or push profile overrides. Needs: source tools/env.sh (EDGECAM_DATA, adb on PATH).
# Usage: tools/pull.sh [--bursts] [--profile] [--stock N] [--push-overrides FILE]
# Access mode comes from the "# ADB_FILES_ACCESS: direct|run-as" comment on the first line of tools/env.sh.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
: "${EDGECAM_DATA:?source tools/env.sh first}"
PKG=com.edgecam.app
FILES=/sdcard/Android/data/$PKG/files
MODE="$(head -n 1 "$HERE/env.sh" | sed -n 's/^# ADB_FILES_ACCESS: *\([a-z-]*\).*/\1/p')"
case "$MODE" in direct|run-as) ;; *) echo "tools/env.sh first line must be '# ADB_FILES_ACCESS: direct' or 'run-as'" >&2; exit 2 ;; esac

BURSTS=0 PROFILE=0 STOCK=0 OVERRIDES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --bursts) BURSTS=1 ;;
    --profile) PROFILE=1 ;;
    --stock) STOCK="${2:?--stock needs a count}"; shift ;;
    --push-overrides) OVERRIDES="${2:?--push-overrides needs a file}"; shift ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift
done
[ "$BURSTS$PROFILE$STOCK$OVERRIDES" = "000" ] && { echo "nothing to do: use --bursts, --profile, --stock N or --push-overrides FILE" >&2; exit 2; }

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

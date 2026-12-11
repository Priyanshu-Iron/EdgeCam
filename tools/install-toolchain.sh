#!/usr/bin/env bash
# Installs the EdgeCam build toolchain on macOS into ~/EdgeCamTools (override with
# EDGECAM_TOOLS). Idempotent: each component is skipped when already present.
# Changes nothing system-wide except `brew install openjdk@21` (keg-only, not linked).
#
#   tools/install-toolchain.sh [--accept-licenses]
#
# --accept-licenses passes the Android SDK licence acceptance to sdkmanager
# non-interactively. Without it, sdkmanager shows the licence text and prompts you.
set -euo pipefail

ACCEPT=0
[[ "${1:-}" == "--accept-licenses" ]] && ACCEPT=1

ROOT="${EDGECAM_TOOLS:-$HOME/EdgeCamTools}"
DOWNLOADS="$ROOT/downloads"
SDK="$ROOT/android-sdk"
VENV="$ROOT/venv"
mkdir -p "$ROOT" "$DOWNLOADS"

# ---- JDK 21 -----------------------------------------------------------------
if ! brew list --versions openjdk@21 >/dev/null 2>&1; then
  brew install openjdk@21
else
  echo "jdk: openjdk@21 already installed, skipping"
fi
JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
export JAVA_HOME
ln -sfn "$JAVA_HOME" "$ROOT/jdk-21"
"$JAVA_HOME/bin/java" -version

# ---- Android command-line tools ----------------------------------------------
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [[ ! -x "$SDKMANAGER" ]]; then
  zip_name="$(curl -fsSL https://dl.google.com/android/repository/repository2-3.xml \
    | grep -o 'commandlinetools-mac-[0-9]*_latest.zip' | sort -t- -k3 -n -u | tail -1)"
  [[ -n "$zip_name" ]] || { echo "could not find cmdline-tools in the repository index" >&2; exit 1; }
  echo "cmdline-tools: downloading $zip_name"
  curl -fL -o "$DOWNLOADS/$zip_name" "https://dl.google.com/android/repository/$zip_name"
  tmp="$(mktemp -d)"
  unzip -q "$DOWNLOADS/$zip_name" -d "$tmp"
  mkdir -p "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$tmp"
else
  echo "cmdline-tools: already installed, skipping"
fi

# ---- SDK packages -------------------------------------------------------------
if (( ACCEPT )); then
  yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null || true
fi
bt="$("$SDKMANAGER" --sdk_root="$SDK" --list 2>/dev/null \
  | grep -Eo 'build-tools;36\.[0-9]+\.[0-9]+ ' | sed 's/ $//' | sort -t';' -k2 -V | tail -1)"
[[ -n "$bt" ]] || { echo "no stable build-tools;36.x found in sdkmanager --list" >&2; exit 1; }
echo "Using $bt"
"$SDKMANAGER" --sdk_root="$SDK" platform-tools "platforms;android-36" "$bt"
for d in platform-tools platforms/android-36 "build-tools/${bt#build-tools;}"; do
  [[ -d "$SDK/$d" ]] || { echo "SDK package missing after install: $d (licence not accepted? rerun with --accept-licenses or in a terminal)" >&2; exit 1; }
done

# ---- Python venv --------------------------------------------------------------
if [[ -x "$VENV/bin/python" ]]; then
  echo "venv: already created, skipping"
else
  python3 -m venv "$VENV"
  "$VENV/bin/python" -m pip install --disable-pip-version-check numpy tifffile pillow matplotlib pytest
fi

# ---- local.properties ---------------------------------------------------------
repo="$(cd "$(dirname "$0")/.." && pwd)"
echo "sdk.dir=$SDK" > "$repo/local.properties"
echo "Done. Run: source tools/env.sh"

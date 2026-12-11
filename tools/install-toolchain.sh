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

# ---- NDK and SDK CMake (C++ pipeline) -----------------------------------------
# Skipped when any version is already installed (e.g. ndk;30.0.16248370, cmake;4.1.2).
# Otherwise installs the newest stable package listed by sdkmanager. SDK CMake
# includes Ninja; CMake 3.31 or later is required.
if compgen -G "$SDK/ndk/*/build/cmake/android.toolchain.cmake" >/dev/null; then
  echo "ndk: $(ls "$SDK/ndk" | sort -V | tail -1) already installed, skipping"
else
  ndk="$("$SDKMANAGER" --sdk_root="$SDK" --list 2>/dev/null \
    | grep -Eo 'ndk;[0-9]+\.[0-9]+\.[0-9]+ ' | sed 's/ $//' | sort -t';' -k2 -V -u | tail -1)"
  [[ -n "$ndk" ]] || { echo "no stable ndk found in sdkmanager --list" >&2; exit 1; }
  echo "Installing $ndk"
  "$SDKMANAGER" --sdk_root="$SDK" "$ndk"
  [[ -d "$SDK/ndk/${ndk#ndk;}" ]] || { echo "SDK package missing after install: $ndk" >&2; exit 1; }
fi
sdk_cmake_ok=0
for c in "$SDK"/cmake/*/bin/cmake; do
  [[ -x "$c" ]] || continue
  v="$(basename "$(dirname "$(dirname "$c")")")"
  if [[ "$(printf '%s\n%s\n' 3.31.0 "$v" | sort -V | head -1)" == "3.31.0" ]]; then sdk_cmake_ok=1; fi
done
if (( sdk_cmake_ok )); then
  echo "sdk cmake: $(ls "$SDK/cmake" | sort -V | tail -1) already installed, skipping"
else
  cm="$("$SDKMANAGER" --sdk_root="$SDK" --list 2>/dev/null \
    | grep -Eo 'cmake;[0-9]+\.[0-9]+\.[0-9]+ ' | sed 's/ $//' | sort -t';' -k2 -V -u | tail -1)"
  [[ -n "$cm" ]] || { echo "no cmake package found in sdkmanager --list" >&2; exit 1; }
  [[ "$(printf '%s\n%s\n' 3.31.0 "${cm#cmake;}" | sort -V | head -1)" == "3.31.0" ]] \
    || { echo "newest SDK $cm is older than 3.31" >&2; exit 1; }
  echo "Installing $cm"
  "$SDKMANAGER" --sdk_root="$SDK" "$cm"
  [[ -x "$SDK/cmake/${cm#cmake;}/bin/cmake" ]] || { echo "SDK package missing after install: $cm" >&2; exit 1; }
fi

# ---- Halide, cmake, ninja (Homebrew) ------------------------------------------
for f in halide cmake ninja; do
  if brew list --versions "$f" >/dev/null 2>&1; then
    echo "$f: $(brew list --versions "$f") already installed, skipping"
  else
    brew install "$f"
  fi
done
[[ -f "$(brew --prefix halide)/lib/cmake/Halide/HalideConfig.cmake" ]] \
  || { echo "Halide CMake package not found under $(brew --prefix halide)" >&2; exit 1; }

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

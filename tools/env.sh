# ADB_FILES_ACCESS: direct
# Session-only environment for EdgeCam on macOS/Linux. Source it: source tools/env.sh
# Changes nothing system-wide. Mirror of tools/env.ps1 (the C++ pipeline part is macOS-only for now).
EDGECAM_TOOLS="${EDGECAM_TOOLS:-$HOME/EdgeCamTools}"
export JAVA_HOME="$EDGECAM_TOOLS/jdk-21"
export ANDROID_HOME="$EDGECAM_TOOLS/android-sdk"
export EDGECAM_DATA="${EDGECAM_DATA:-$HOME/EdgeCamData}"
mkdir -p "$EDGECAM_DATA"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$EDGECAM_TOOLS/venv/bin:$PATH"
# C++ pipeline: newest SDK CMake (bundles Ninja) first on PATH, newest NDK, Homebrew Halide.
_edgecam_newest() { [ -d "$1" ] && find "$1" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1; }
_cm="$(_edgecam_newest "$ANDROID_HOME/cmake")"
[ -n "$_cm" ] && export PATH="$_cm/bin:$PATH"
_ndk="$(_edgecam_newest "$ANDROID_HOME/ndk")"
[ -n "$_ndk" ] && export ANDROID_NDK_HOME="$_ndk"
if command -v brew >/dev/null 2>&1 && _hl="$(brew --prefix halide 2>/dev/null)" && [ -d "$_hl" ]; then
  export HALIDE_ROOT="$_hl"
  case ":${CMAKE_PREFIX_PATH:-}:" in
    *":$HALIDE_ROOT:"*) ;;
    *) export CMAKE_PREFIX_PATH="$HALIDE_ROOT${CMAKE_PREFIX_PATH:+:$CMAKE_PREFIX_PATH}" ;;
  esac
fi
unset _cm _ndk _hl
unset -f _edgecam_newest

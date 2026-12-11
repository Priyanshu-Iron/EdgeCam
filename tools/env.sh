# ADB_FILES_ACCESS: direct
# Session-only environment for EdgeCam on macOS/Linux. Source it: source tools/env.sh
# Changes nothing system-wide. Mirror of tools/env.ps1.
EDGECAM_TOOLS="${EDGECAM_TOOLS:-$HOME/EdgeCamTools}"
export JAVA_HOME="$EDGECAM_TOOLS/jdk-21"
export ANDROID_HOME="$EDGECAM_TOOLS/android-sdk"
export EDGECAM_DATA="${EDGECAM_DATA:-$HOME/EdgeCamData}"
mkdir -p "$EDGECAM_DATA"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$EDGECAM_TOOLS/venv/bin:$PATH"

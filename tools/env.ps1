# ADB_FILES_ACCESS: direct
# Session-only environment for EdgeCam. Dot-source it: . .\tools\env.ps1
# Changes nothing system-wide.
$env:JAVA_HOME = 'C:\EdgeCamTools\jdk-21'
$env:ANDROID_HOME = 'C:\EdgeCamTools\android-sdk'
$env:EDGECAM_DATA = 'C:\EdgeCamData'
if (-not (Test-Path $env:EDGECAM_DATA)) { New-Item -ItemType Directory -Force -Path $env:EDGECAM_DATA | Out-Null }
$env:PATH = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;C:\EdgeCamTools\venv\Scripts;$env:PATH"

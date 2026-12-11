# Pull EdgeCam data from the phone, or push profile overrides. Needs: . .\tools\env.ps1 (EDGECAM_DATA, adb on PATH).
# Usage: .\tools\pull.ps1 [-Bursts] [-Profile] [-Stock <n>] [-PushOverrides <file>]
# Access mode comes from the "# ADB_FILES_ACCESS: direct|run-as" comment on the first line of tools\env.ps1.
param(
    [switch]$Bursts,
    [switch]$Profile,
    [int]$Stock = 0,
    [string]$PushOverrides = ''
)
$ErrorActionPreference = 'Stop'
if (-not $env:EDGECAM_DATA) { throw 'dot-source tools\env.ps1 first' }
$pkg = 'com.edgecam.app'
$files = "/sdcard/Android/data/$pkg/files"
$first = Get-Content (Join-Path $PSScriptRoot 'env.ps1') -TotalCount 1
if ($first -notmatch '^#\s*ADB_FILES_ACCESS:\s*(direct|run-as)') { throw "tools\env.ps1 first line must be '# ADB_FILES_ACCESS: direct' or 'run-as'" }
$mode = $Matches[1]
if (-not ($Bursts -or $Profile -or $Stock -gt 0 -or $PushOverrides)) { throw 'nothing to do: use -Bursts, -Profile, -Stock <n> or -PushOverrides <file>' }

if ($Bursts) {
    $dest = Join-Path $env:EDGECAM_DATA 'bursts'
    New-Item -ItemType Directory -Force $dest | Out-Null
    $listing = if ($mode -eq 'direct') { adb shell "ls $files/bursts" } else { adb shell "run-as $pkg ls files/bursts" }
    foreach ($name in ($listing | ForEach-Object { $_.Trim() } | Where-Object { $_ })) {
        if (Test-Path (Join-Path $dest $name)) { Write-Host "skip $name (present)"; continue }
        Write-Host "pull $name"
        if ($mode -eq 'direct') {
            adb pull "$files/bursts/$name" "$dest\" | Out-Null
        } else {
            $tar = Join-Path $env:TEMP "$name.tar"
            cmd /c "adb exec-out run-as $pkg tar -c -C files/bursts $name > `"$tar`""
            tar -x -f $tar -C $dest
            Remove-Item $tar
        }
    }
}

if ($Profile) {
    $dest = Join-Path $env:EDGECAM_DATA 'profile'
    New-Item -ItemType Directory -Force $dest | Out-Null
    if ($mode -eq 'direct') {
        adb pull "$files/device_profile.json" "$dest\" | Out-Null
    } else {
        cmd /c "adb exec-out run-as $pkg cat files/device_profile.json > `"$dest\device_profile.json`""
    }
    Write-Host "profile -> $dest\device_profile.json"
}

if ($Stock -gt 0) {
    $dest = Join-Path $env:EDGECAM_DATA 'stock'
    New-Item -ItemType Directory -Force $dest | Out-Null
    $names = adb shell 'ls -t /sdcard/DCIM/Camera' | ForEach-Object { $_.Trim() } | Where-Object { $_ } | Select-Object -First $Stock
    foreach ($name in $names) {
        adb pull "/sdcard/DCIM/Camera/$name" "$dest\" | Out-Null
        Write-Host "stock $name"
    }
}

if ($PushOverrides) {
    if (-not (Test-Path $PushOverrides)) { throw "no such file: $PushOverrides" }
    if ($mode -eq 'direct') {
        adb push $PushOverrides "$files/profile_overrides.json" | Out-Null
    } else {
        adb push $PushOverrides /data/local/tmp/profile_overrides.json | Out-Null
        adb shell "run-as $pkg cp /data/local/tmp/profile_overrides.json files/profile_overrides.json"
        adb shell rm /data/local/tmp/profile_overrides.json
    }
    Write-Host 'pushed overrides'
}

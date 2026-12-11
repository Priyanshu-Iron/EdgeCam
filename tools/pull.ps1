# Pull EdgeCam data from the phone, or push profile overrides. Needs: . .\tools\env.ps1 (EDGECAM_DATA, adb on PATH).
# Usage: .\tools\pull.ps1 [-Bursts] [-Profile] [-Stock <n>] [-PushOverrides <file>]
#        [-CalibrationRuns [-DeletePulledRuns]] [-PushCalibration <dir>] [-PullCalibration]
# Access mode comes from the "# ADB_FILES_ACCESS: direct|run-as" comment on the first line of tools\env.ps1.
param(
    [switch]$Bursts,
    [switch]$Profile,
    [int]$Stock = 0,
    [string]$PushOverrides = '',
    [switch]$CalibrationRuns,
    [switch]$DeletePulledRuns,
    [string]$PushCalibration = '',
    [switch]$PullCalibration
)
$ErrorActionPreference = 'Stop'
if (-not $env:EDGECAM_DATA) { throw 'dot-source tools\env.ps1 first' }
$pkg = 'com.edgecam.app'
$files = "/sdcard/Android/data/$pkg/files"
$first = Get-Content (Join-Path $PSScriptRoot 'env.ps1') -TotalCount 1
if ($first -notmatch '^#\s*ADB_FILES_ACCESS:\s*(direct|run-as)') { throw "tools\env.ps1 first line must be '# ADB_FILES_ACCESS: direct' or 'run-as'" }
$mode = $Matches[1]
if (-not ($Bursts -or $Profile -or $Stock -gt 0 -or $PushOverrides -or $CalibrationRuns -or $PushCalibration -or $PullCalibration)) {
    throw 'nothing to do: use -Bursts, -Profile, -Stock <n>, -PushOverrides <file>, -CalibrationRuns, -PushCalibration <dir> or -PullCalibration'
}
if ($DeletePulledRuns -and -not $CalibrationRuns) { throw '-DeletePulledRuns needs -CalibrationRuns' }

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

function Invoke-Phone([string]$cmd) {
    if ($mode -eq 'direct') { adb shell $cmd } else { adb shell "run-as $pkg $cmd" }
}
function Get-PhonePath([string]$rel) { if ($mode -eq 'direct') { "$files/$rel" } else { "files/$rel" } }
function Copy-PhoneDir([string]$rel, [string]$destDir) {
    New-Item -ItemType Directory -Force $destDir | Out-Null
    if ($mode -eq 'direct') {
        adb pull "$files/$rel" "$destDir\" | Out-Null
    } else {
        $name = Split-Path $rel -Leaf
        $parent = (Split-Path $rel -Parent).Replace('\', '/')
        $tar = Join-Path $env:TEMP "$name.tar"
        cmd /c "adb exec-out run-as $pkg tar -c -C files/$parent $name > `"$tar`""
        tar -x -f $tar -C $destDir
        Remove-Item $tar
    }
}
function Get-PhoneCount([string]$phonePath) { [int](Invoke-Phone "find $phonePath -type f | wc -l" | Select-Object -First 1).Trim() }
function Get-PhoneBytes([string]$phonePath) {
    [long](Invoke-Phone "find $phonePath -type f -exec stat -c %s {} +" | ForEach-Object { [long]$_.Trim() } | Measure-Object -Sum).Sum
}
function Get-LocalStats([string]$dir) {
    $m = Get-ChildItem $dir -Recurse -File | Measure-Object -Property Length -Sum
    @{ Count = [int]$m.Count; Bytes = [long]$m.Sum }
}

if ($CalibrationRuns) {
    $dest = Join-Path $env:EDGECAM_DATA 'calibration\runs'
    New-Item -ItemType Directory -Force $dest | Out-Null
    $names = Invoke-Phone "ls $(Get-PhonePath 'calibration/runs')" | ForEach-Object { $_.Trim() } | Where-Object { $_ }
    # Mirrors pull.sh: pull into <runs>\.partial\<id> and move into place once adb finishes; a run present locally is
    # pulled again when its file count or byte total differs from the phone's.
    $stage = Join-Path $dest '.partial'
    foreach ($name in $names) {
        $local = Join-Path $dest $name
        $phonePath = Get-PhonePath "calibration/runs/$name"
        $pc = Get-PhoneCount $phonePath
        $pb = Get-PhoneBytes $phonePath
        $fetch = $true
        if (Test-Path $local) {
            $stats = Get-LocalStats $local
            if ($pc -eq $stats.Count -and $pb -eq $stats.Bytes) {
                Write-Host "skip $name (present)"; $fetch = $false
            } else {
                Write-Host "refresh $name (phone $pc files $pb bytes, local $($stats.Count) files $($stats.Bytes) bytes)"
            }
        } else {
            Write-Host "pull $name"
        }
        if ($fetch) {
            $staged = Join-Path $stage $name
            if (Test-Path $staged) { Remove-Item -Recurse -Force $staged }
            Copy-PhoneDir "calibration/runs/$name" $stage
            if ($LASTEXITCODE -ne 0) { throw "pull of $name failed; $local is unchanged" }
            if (Test-Path $local) { Remove-Item -Recurse -Force $local }
            Move-Item $staged $local
            Remove-Item $stage -ErrorAction SilentlyContinue
        }
        if ($DeletePulledRuns) {
            $pc = Get-PhoneCount $phonePath
            $pb = Get-PhoneBytes $phonePath
            $stats = Get-LocalStats $local
            if ($pc -eq $stats.Count -and $pb -eq $stats.Bytes) {
                Invoke-Phone "rm -r $phonePath" | Out-Null
                Write-Host "deleted $name on the phone ($($stats.Count) files, $($stats.Bytes) bytes)"
            } else {
                Write-Host "kept ${name}: size differs (phone $pc files $pb bytes, local $($stats.Count) files $($stats.Bytes) bytes)"
            }
        }
    }
}

if ($PullCalibration) {
    $tmp = Join-Path $env:TEMP ("edgecam_store_" + [guid]::NewGuid())
    Copy-PhoneDir 'calibration/store' $tmp
    $target = Join-Path $env:EDGECAM_DATA 'calibration\phone-store'
    if (Test-Path $target) { Remove-Item -Recurse -Force $target }
    New-Item -ItemType Directory -Force (Split-Path $target) | Out-Null
    Move-Item (Join-Path $tmp 'store') $target
    Remove-Item $tmp
    Write-Host "calibration store -> $target"
}

if ($PushCalibration) {
    if (-not (Test-Path $PushCalibration)) { throw "no such folder: $PushCalibration" }
    $py = 'import sys; sys.path.insert(0, sys.argv[1]); from edgecam_tools import calib_store; p = calib_store.validate(sys.argv[2]); print(chr(10).join(p)); sys.exit(1 if p else 0)'
    $problems = python -c $py $PSScriptRoot $PushCalibration
    if ($LASTEXITCODE -ne 0) { Write-Host "not pushing ${PushCalibration}:"; Write-Host ($problems -join "`n"); exit 2 }
    $camId = (Get-Content (Join-Path $PushCalibration 'calibration.json') -Raw | ConvertFrom-Json).cameraId
    if ($camId -notmatch '^[A-Za-z0-9_-]+$') { throw "bad cameraId '$camId' in calibration.json" }
    if ($mode -eq 'direct') {
        adb shell "mkdir -p $files/calibration/incoming/$camId"
        adb push "$PushCalibration/." "$files/calibration/incoming/$camId/" | Out-Null
    } else {
        adb shell 'rm -rf /data/local/tmp/calib_incoming && mkdir -p /data/local/tmp/calib_incoming'
        adb push "$PushCalibration/." /data/local/tmp/calib_incoming/ | Out-Null
        adb shell "run-as $pkg mkdir -p files/calibration/incoming/$camId && run-as $pkg cp -r /data/local/tmp/calib_incoming/. files/calibration/incoming/$camId/"
        adb shell 'rm -r /data/local/tmp/calib_incoming'
    }
    Write-Host "pushed calibration for camera $camId; open the Calibrate tab to import it"
}

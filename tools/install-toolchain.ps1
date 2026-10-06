<#
.SYNOPSIS
  Installs the EdgeCam build toolchain into C:\EdgeCamTools. Idempotent: each
  component is skipped when already present. Changes nothing system-wide.

.PARAMETER AcceptLicenses
  Pass the Android SDK licence acceptance to sdkmanager non-interactively.
  Without it, sdkmanager shows the licence text and prompts you.
#>
[CmdletBinding()]
param(
    [switch]$AcceptLicenses,
    [string]$Root = 'C:\EdgeCamTools',
    [string]$GradleVersion = '9.6.0',      # minimum/default Gradle for AGP 9.4.x
    [string]$PythonExe = ''
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$downloads = Join-Path $Root 'downloads'
$jdkDir    = Join-Path $Root 'jdk-21'
$sdkDir    = Join-Path $Root 'android-sdk'
$gradleDir = Join-Path $Root 'gradle-bootstrap'
$venvDir   = Join-Path $Root 'venv'
New-Item -ItemType Directory -Force -Path $Root, $downloads | Out-Null

# sdkmanager writes a deprecation warning to stderr; do not let that abort the script.
function Invoke-Native([scriptblock]$Block) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Block 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $prev }
}

function Get-Download([string]$Url, [string]$OutFile) {
    if (-not (Test-Path $OutFile)) {
        Write-Host "Downloading $Url"
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing
    }
}

function Assert-Sha256([string]$File, [string]$Expected) {
    $actual = (Get-FileHash -Algorithm SHA256 $File).Hash.ToLowerInvariant()
    if ($actual -ne $Expected.Trim().ToLowerInvariant()) {
        Remove-Item $File -Force
        throw "SHA-256 mismatch for $File. expected=$Expected actual=$actual"
    }
    Write-Host "SHA-256 OK: $File"
}

# Extracts a zip into a fresh private directory and returns its single top-level folder.
function Expand-ToFresh([string]$Zip, [string]$Name) {
    $dest = Join-Path $downloads "extract-$Name"
    if (Test-Path $dest) { Remove-Item $dest -Recurse -Force }
    New-Item -ItemType Directory -Path $dest | Out-Null
    Expand-Archive -Path $Zip -DestinationPath $dest -Force
    return $dest
}

# ---- JDK 21 (Temurin) ------------------------------------------------------
if (Test-Path (Join-Path $jdkDir 'bin\java.exe')) {
    Write-Host 'jdk-21: already installed, skipping'
} else {
    $api = 'https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=windows'
    $pkg = (Invoke-RestMethod $api)[0].binary.package
    $zip = Join-Path $downloads $pkg.name
    Get-Download 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse' $zip
    Assert-Sha256 $zip $pkg.checksum
    $tmp = Expand-ToFresh $zip 'jdk'
    $inner = Get-ChildItem $tmp -Directory | Select-Object -First 1
    Move-Item $inner.FullName $jdkDir
    Remove-Item $tmp -Recurse -Force
}
$env:JAVA_HOME = $jdkDir
$env:PATH = "$jdkDir\bin;$env:PATH"

# ---- Android command-line tools + SDK packages -----------------------------
$sdkmanager = Join-Path $sdkDir 'cmdline-tools\latest\bin\sdkmanager.bat'
if (Test-Path $sdkmanager) {
    Write-Host 'android cmdline-tools: already installed, skipping'
} else {
    $page = (Invoke-WebRequest 'https://developer.android.com/studio#command-line-tools-only' -UseBasicParsing).Content
    $m = [regex]::Match($page, 'https://dl\.google\.com/android/repository/commandlinetools-win-\d+_latest\.zip')
    if (-not $m.Success) { throw 'Could not find the Windows command-line tools link on developer.android.com' }
    $zip = Join-Path $downloads (Split-Path $m.Value -Leaf)
    Get-Download $m.Value $zip
    $tmp = Expand-ToFresh $zip 'cmdline-tools'
    New-Item -ItemType Directory -Force -Path (Join-Path $sdkDir 'cmdline-tools') | Out-Null
    Move-Item (Join-Path $tmp 'cmdline-tools') (Join-Path $sdkDir 'cmdline-tools\latest')
    Remove-Item $tmp -Recurse -Force
}
Invoke-Native { & $sdkmanager "--sdk_root=$sdkDir" --version } | Select-Object -Last 1
if ($LASTEXITCODE -ne 0) { throw 'sdkmanager --version failed' }

# Licences: only run when not already accepted.
if (-not (Test-Path (Join-Path $sdkDir 'licenses\android-sdk-license'))) {
    if ($AcceptLicenses) {
        Write-Host 'Accepting Android SDK licences (-AcceptLicenses given)'
        # PowerShell pipes do not reach the .bat's stdin reliably; redirect from a file via cmd.
        $answers = Join-Path $downloads 'licence-answers.txt'
        [IO.File]::WriteAllText($answers, ("y`r`n" * 30))
        Invoke-Native { cmd /c "`"$sdkmanager`" --sdk_root=$sdkDir --licenses < `"$answers`"" } | Out-Null
        Remove-Item $answers -Force
    } else {
        Write-Host 'Android SDK licences must be accepted. sdkmanager will prompt now.'
        Invoke-Native { & $sdkmanager "--sdk_root=$sdkDir" --licenses }
    }
    if (-not (Test-Path (Join-Path $sdkDir 'licenses\android-sdk-license'))) { throw 'Android SDK licence was not accepted' }
}

# Latest stable build-tools 36.x, read from sdkmanager itself.
$listing = Invoke-Native { & $sdkmanager "--sdk_root=$sdkDir" --list }
$bt = $listing | ForEach-Object { if ($_ -match 'build-tools;(36\.\d+\.\d+)\s*\|') { $Matches[1] } } |
    Sort-Object { [version]$_ } | Select-Object -Last 1
if (-not $bt) { throw 'No stable build-tools;36.x found in sdkmanager --list' }
Write-Host "Using build-tools $bt"
$wanted = @('platform-tools', 'platforms;android-36', "build-tools;$bt")
$missing = $wanted | Where-Object { -not (Test-Path (Join-Path $sdkDir ($_ -replace ';', '\'))) }
if ($missing) {
    Invoke-Native { & $sdkmanager "--sdk_root=$sdkDir" @missing } | Where-Object { $_ -notmatch '^\[' }
    if ($LASTEXITCODE -ne 0) { throw 'sdkmanager package install failed' }
} else {
    Write-Host 'SDK packages: already installed, skipping'
}

# ---- Gradle bootstrap (used once to generate the wrapper) -------------------
$gradleHome = Join-Path $gradleDir "gradle-$GradleVersion"
if (Test-Path (Join-Path $gradleHome 'bin\gradle.bat')) {
    Write-Host 'gradle-bootstrap: already installed, skipping'
} else {
    $base = "https://services.gradle.org/distributions/gradle-$GradleVersion-bin.zip"
    $zip = Join-Path $downloads "gradle-$GradleVersion-bin.zip"
    Get-Download $base $zip
    $sha = (Invoke-WebRequest "$base.sha256" -UseBasicParsing).Content
    if ($sha -is [byte[]]) { $sha = [Text.Encoding]::ASCII.GetString($sha) }
    Assert-Sha256 $zip $sha
    $tmp = Expand-ToFresh $zip 'gradle'
    New-Item -ItemType Directory -Force -Path $gradleDir | Out-Null
    Move-Item (Join-Path $tmp "gradle-$GradleVersion") $gradleHome
    Remove-Item $tmp -Recurse -Force
}

# ---- Python venv ------------------------------------------------------------
$venvPython = Join-Path $venvDir 'Scripts\python.exe'
if (Test-Path $venvPython) {
    Write-Host 'venv: already created, skipping'
} else {
    if (-not $PythonExe) {
        $cmd = Get-Command python -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -notmatch 'WindowsApps') { $PythonExe = $cmd.Source }
        else { $PythonExe = 'C:\Users\PriyanshuSingh\AppData\Local\Programs\Python\Python314\python.exe' }
    }
    & $PythonExe -m venv $venvDir
    if ($LASTEXITCODE -ne 0) { throw 'python -m venv failed' }
    & $venvPython -m pip install --disable-pip-version-check numpy tifffile pillow matplotlib pytest
    if ($LASTEXITCODE -ne 0) { throw 'pip install failed' }
}

Write-Host 'Toolchain ready. Next: . .\tools\env.ps1'

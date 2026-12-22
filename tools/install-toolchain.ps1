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

# Runs a native command block and returns its output lines. sdkmanager writes a deprecation
# warning to stderr, so stderr must not abort the script. The native exit code is captured
# here and a non-zero code throws unless -AllowFailure is given.
# Output streams to the console line by line as it is produced. With -Capture the lines are
# returned to the caller instead of being shown.
function Invoke-Native([scriptblock]$Block, [switch]$Capture, [switch]$AllowFailure) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $global:LASTEXITCODE = 0
    $lines = New-Object System.Collections.Generic.List[string]
    try {
        & $Block 2>&1 | ForEach-Object {
            $line = "$_"
            $lines.Add($line)
            if (-not $Capture) { Write-Host $line }
        }
        $code = $global:LASTEXITCODE
    } finally { $ErrorActionPreference = $prev }
    if ($code -ne 0 -and -not $AllowFailure) {
        throw "Native command failed with exit code $code. Last output: $((@($lines) | Select-Object -Last 5) -join ' | ')"
    }
    if ($Capture) { return @($lines) }
}

# Runs a program attached to the console (no capture, no pipe) so the user can read prompts
# and type answers. Throws on non-zero exit.
function Invoke-Interactive([string]$File, [string[]]$Arguments) {
    $p = Start-Process -FilePath $env:ComSpec -ArgumentList (@('/c', "`"$File`"") + $Arguments) `
        -NoNewWindow -Wait -PassThru
    if ($p.ExitCode -ne 0) { throw "Command failed with exit code $($p.ExitCode): $File" }
}

# Finds a real Python 3 interpreter without assuming a user name or version.
function Find-Python {
    $py = Get-Command py -ErrorAction SilentlyContinue
    if ($py) {
        $exe = & $py.Source -3 -c 'import sys; print(sys.executable)' 2>$null
        if ($LASTEXITCODE -eq 0 -and $exe -and (Test-Path "$exe")) { return "$exe" }
    }
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source -notmatch 'WindowsApps') { return $cmd.Source }
    $dirs = @("$env:LOCALAPPDATA\Programs\Python", $env:ProgramFiles, ${env:ProgramFiles(x86)}) |
        Where-Object { $_ -and (Test-Path $_) }
    foreach ($d in $dirs) {
        $hit = Get-ChildItem $d -Directory -Filter 'Python3*' -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'python.exe' } |
            Where-Object { Test-Path $_ } | Select-Object -First 1
        if ($hit) { return $hit }
    }
    throw 'No Python 3 interpreter found. Install Python 3 or pass -PythonExe <path>.'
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
Invoke-Native -Capture { & $sdkmanager "--sdk_root=$sdkDir" --version } | Where-Object { $_ } | Select-Object -Last 1

# Licences: only run when not already accepted.
if (-not (Test-Path (Join-Path $sdkDir 'licenses\android-sdk-license'))) {
    if ($AcceptLicenses) {
        Write-Host 'Accepting Android SDK licences (-AcceptLicenses given)'
        # PowerShell pipes do not reach the .bat's stdin reliably; redirect from a file via cmd.
        $answers = Join-Path $downloads 'licence-answers.txt'
        [IO.File]::WriteAllText($answers, ("y`r`n" * 30))
        try {
            Invoke-Native -Capture { cmd /c "`"$sdkmanager`" --sdk_root=$sdkDir --licenses < `"$answers`"" } | Out-Null
        } finally { Remove-Item $answers -Force -ErrorAction SilentlyContinue }
    } else {
        Write-Host 'Android SDK licences must be accepted. sdkmanager will prompt now.'
        Invoke-Interactive $sdkmanager @("--sdk_root=$sdkDir", "--licenses")
    }
    # Confirm sdkmanager now reports every licence accepted (a partial acceptance fails here).
    $check = Invoke-Native -Capture { cmd /c "`"$sdkmanager`" --sdk_root=$sdkDir --licenses < NUL" }
    if (-not ($check -match 'All SDK package licenses accepted')) {
        throw 'Not all Android SDK licences were accepted. Re-run, accepting every licence.'
    }
}

# Latest stable build-tools 36.x, read from sdkmanager itself.
$listing = Invoke-Native -Capture { & $sdkmanager "--sdk_root=$sdkDir" --list }
$bt = $listing | ForEach-Object { if ($_ -match 'build-tools;(36\.\d+\.\d+)\s*\|') { $Matches[1] } } |
    Sort-Object { [version]$_ } | Select-Object -Last 1
if (-not $bt) { throw 'No stable build-tools;36.x found in sdkmanager --list' }
Write-Host "Using build-tools $bt"
$wanted = @('platform-tools', 'platforms;android-36', "build-tools;$bt")
$missing = $wanted | Where-Object { -not (Test-Path (Join-Path $sdkDir ($_ -replace ';', '\'))) }
if ($missing) {
    Invoke-Native { & $sdkmanager "--sdk_root=$sdkDir" @missing }
    $stillMissing = $wanted | Where-Object { -not (Test-Path (Join-Path $sdkDir ($_ -replace ';', '\'))) }
    if ($stillMissing) { throw "SDK packages missing after install: $($stillMissing -join ', ')" }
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
    if (-not $PythonExe) { $PythonExe = Find-Python }
    Write-Host "Using Python: $PythonExe"
    Invoke-Native { & $PythonExe -m venv $venvDir }
    Invoke-Native { & $venvPython -m pip install --disable-pip-version-check -r (Join-Path $PSScriptRoot "requirements.txt") }
}

Write-Host 'Toolchain ready. Next: . .\tools\env.ps1'

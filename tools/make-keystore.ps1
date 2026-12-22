# Creates the EdgeCam release key on Windows. Run it yourself; back up the result.
# Usage: tools\make-keystore.ps1 [-Out PATH] [-Alias NAME] [-WriteProperties]
param([string]$Out = (Join-Path $HOME '.edgecam\release.p12'), [string]$Alias = 'edgecam', [switch]$WriteProperties)
$ErrorActionPreference = 'Stop'
function Die($message) { Write-Host "make-keystore: $message"; exit 2 }
function Warn {
    Write-Host 'BACK UP this key and its password in two places off this machine.'
    Write-Host 'Without them you cannot update an installed EdgeCam; it must be uninstalled first.'
}
function Read-Password($prompt) {
    $secure = Read-Host $prompt -AsSecureString
    [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure))
}
function Protect($path) { icacls $path /inheritance:r /grant:r "$($env:USERNAME):(F)" | Out-Null }

$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
$properties = Join-Path $repo 'keystore.properties'
if ($Out.StartsWith($repo + '\', [StringComparison]::OrdinalIgnoreCase)) { Die "refusing to put a key inside the repository: $Out" }
if (Test-Path $Out) { Die "already exists, not overwriting: $Out" }
if ($WriteProperties -and (Test-Path $properties)) { Die 'keystore.properties already exists, not overwriting' }
if (-not (Get-Command keytool -ErrorAction SilentlyContinue)) { Die 'keytool not found; run . tools\env.ps1' }

Warn
$password = Read-Password 'New key password (8 or more characters)'
if ($password -cne (Read-Password 'Again')) { Die 'passwords differ' }
if ($password.Length -lt 8) { Die 'the password needs at least 8 characters' }
if ($password.Contains('\') -or $password.Trim() -cne $password) { Die 'the password must not contain a backslash or start or end with a space' }

$pw = New-TemporaryFile
try {
    Protect $pw.FullName
    [IO.File]::WriteAllText($pw.FullName, $password)
    New-Item -ItemType Directory -Force (Split-Path $Out) | Out-Null
    keytool -genkeypair -storetype PKCS12 -keystore $Out -alias $Alias -keyalg RSA -keysize 4096 -validity 10000 `
        -dname 'CN=EdgeCam, O=Priyanshu' -storepass:file $pw.FullName -keypass:file $pw.FullName
    if ($LASTEXITCODE -ne 0) { Die 'keytool failed' }
    Protect $Out
} finally { Remove-Item -Force $pw.FullName }
Write-Host "Created $Out (alias $Alias)"
if ($WriteProperties) {
    Write-Host 'Writing keystore.properties with storeFile, storePassword, keyAlias and keyPassword (gitignored).'
    $store = $Out.Replace('\', '/')
    [IO.File]::WriteAllText($properties, "storeFile=$store`nstorePassword=$password`nkeyAlias=$Alias`nkeyPassword=$password`n")
    Protect $properties
}
Warn

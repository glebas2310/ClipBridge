# Windows-only helper for a private, re-usable release signing identity.
# The .p12 key stays outside the repository. The password is DPAPI-protected for this Windows account.
[CmdletBinding()]
param(
    [string]$Gradle = "$PSScriptRoot\gradlew.bat",
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
$keyDir = Join-Path $env:LOCALAPPDATA 'ClipBridgeSigning'
$keyPath = Join-Path $keyDir 'ClipBridge.p12'
$passPath = Join-Path $keyDir 'password.dpapi'
$keytool = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\keytool.exe' } else { 'keytool.exe' }
$previous = @{}
foreach ($name in 'CLIPBRIDGE_KEYSTORE', 'CLIPBRIDGE_STORE_PASSWORD', 'CLIPBRIDGE_KEY_ALIAS', 'CLIPBRIDGE_KEY_PASSWORD') {
    $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
Push-Location -LiteralPath $PSScriptRoot
try {
    $env:CLIPBRIDGE_KEYSTORE = $keyPath
    $env:CLIPBRIDGE_KEY_ALIAS = 'clipbridge'
    if (!(Test-Path -LiteralPath $keyPath) -and !(Test-Path -LiteralPath $passPath)) {
        New-Item -ItemType Directory -Force -Path $keyDir | Out-Null
        $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        $bytes = New-Object byte[] 32
        try { $random.GetBytes($bytes) } finally { $random.Dispose() }
        $env:CLIPBRIDGE_STORE_PASSWORD = [Convert]::ToBase64String($bytes)
        & $keytool -genkeypair -storetype PKCS12 -keystore $keyPath -storepass:env CLIPBRIDGE_STORE_PASSWORD -keyalg RSA -keysize 3072 -dname 'CN=ClipBridge' -alias clipbridge -validity 10000
        if ($LASTEXITCODE) { throw "keytool exited with code $LASTEXITCODE" }
        $env:CLIPBRIDGE_STORE_PASSWORD | ConvertTo-SecureString -AsPlainText -Force | ConvertFrom-SecureString | Set-Content -LiteralPath $passPath
    }
    if (!(Test-Path -LiteralPath $keyPath) -or !(Test-Path -LiteralPath $passPath)) {
        throw "Incomplete signing credentials. Restore both ClipBridge.p12 and password.dpapi in $keyDir."
    }
    $password = (Get-Content -LiteralPath $passPath -Raw).Trim() | ConvertTo-SecureString
    $env:CLIPBRIDGE_STORE_PASSWORD = [System.Net.NetworkCredential]::new('', $password).Password
    $env:CLIPBRIDGE_KEY_PASSWORD = $env:CLIPBRIDGE_STORE_PASSWORD
    $tasks = @("assembleRelease")
    if ($Offline) { $tasks += "--offline" }
    & $Gradle @tasks
    if ($LASTEXITCODE) { throw "Gradle exited with code $LASTEXITCODE" }
    New-Item -ItemType Directory -Force -Path ..\dist | Out-Null
    Copy-Item -LiteralPath app\build\outputs\apk\release\app-release.apk -Destination ..\dist\ClipBridge.apk
    Get-FileHash -LiteralPath ..\dist\ClipBridge.apk
} finally {
    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
    Pop-Location
}

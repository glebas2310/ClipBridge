# Install into a new private test directory. Never replace a user installation.
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..").Path
$dir = Join-Path $root (".tools\setup-check-" + [guid]::NewGuid().ToString("N"))
$uninstallKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\ClipBridge'
$shortcut = Join-Path ([Environment]::GetFolderPath('Programs')) 'ClipBridge.lnk'
$auto = (Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -ErrorAction SilentlyContinue).ClipBridge
if ((Test-Path $dir) -or (Test-Path $uninstallKey) -or (Test-Path $shortcut) -or $auto -or
    (Get-Process -Name ClipBridge -ErrorAction SilentlyContinue)) {
    throw 'A ClipBridge installation or active process already exists. Skipping installation test.'
}
$install = Start-Process -FilePath "$root\dist\ClipBridge-Setup.exe" -ArgumentList "/S /D=$dir" -WindowStyle Hidden -Wait -PassThru
if ($install.ExitCode -ne 0) { throw 'Install failed' }
try {
    if (!(Test-Path $uninstallKey) -or !(Test-Path $shortcut)) { throw 'Registration failed' }
    if ((Get-FileHash "$dir\ClipBridge.exe").Hash -ne (Get-FileHash "$root\dist\ClipBridge.exe").Hash) { throw 'Bad payload' }
    $check = Start-Process -FilePath "$dir\ClipBridge.exe" -ArgumentList '--self-check' -WindowStyle Hidden -Wait -PassThru
    if ($check.ExitCode -ne 0) { throw 'Installed package self-check failed' }
    'PASS installed EXE, SHA-256, shortcut and registration'
} finally {
    $uninstall = Start-Process -FilePath "$dir\Uninstall-ClipBridge.exe" -ArgumentList '/S' -WindowStyle Hidden -Wait -PassThru
    if ($uninstall.ExitCode -ne 0 -or (Test-Path $uninstallKey) -or (Test-Path $shortcut) -or (Test-Path "$dir\ClipBridge.exe")) {
        throw 'Uninstallation failed'
    }
    'PASS uninstallation'
}

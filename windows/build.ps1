param([string]$Dotnet = 'dotnet', [string]$OutputDirectory = "$PSScriptRoot\..\dist")
$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$tools = Join-Path $root '.tools'
$dist = [IO.Path]::GetFullPath($OutputDirectory)
New-Item -ItemType Directory -Force -Path $dist, $tools | Out-Null
& $Dotnet publish "$PSScriptRoot\ClipBridge\ClipBridge.csproj" -r win-x64 -c Release --self-contained true -o "$tools\publish" -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -p:DebugType=None
if ($LASTEXITCODE) { throw "Windows publish failed" }
Copy-Item -LiteralPath "$tools\publish\ClipBridge.exe" -Destination $dist -Force
$archive = "$tools\nsis.zip"
if (!(Test-Path $archive)) {
    Invoke-WebRequest 'https://api.nuget.org/v3-flatcontainer/nsis-package/3.13.0.1/nsis-package.3.13.0.1.nupkg' -OutFile $archive
}
if ((Get-FileHash $archive).Hash -ne "37414EBF3EB3855643330340B9084A0CA9F74C2E3155EB3216E31CC88A05A41D") { throw 'NSIS package checksum mismatch' }
Expand-Archive -LiteralPath $archive -DestinationPath "$tools\nsis" -Force
& "$tools\nsis\NSIS\makensis.exe" /INPUTCHARSET UTF8 "/DOUTPUT_DIR=$dist" "$PSScriptRoot\installer.nsi"
if ($LASTEXITCODE) { throw "Installer compilation failed" }
Get-FileHash "$dist\ClipBridge*.exe"

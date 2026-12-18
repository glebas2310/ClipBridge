param(
    [string]$Dotnet = "dotnet",
    [string]$Java = "$env:JAVA_HOME\bin\java.exe",
    [string]$Lib = "$PSScriptRoot\..\..\.tools\android\gradle-8.10.2\lib",
    [switch]$Large
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$tools = Join-Path $root ".tools"
New-Item -ItemType Directory -Force -Path $tools | Out-Null
if (!(Test-Path "$tools\json.jar")) {
    Invoke-WebRequest "https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar" -OutFile "$tools\json.jar"
}
if ((Get-FileHash "$tools\json.jar").Hash -ne "3EA61B2A06E31EDF1C91134FE9106B0EBB16628BE169F3DB75BC7A2B06B45796") { throw "org.json checksum" }
& $Dotnet build "$PSScriptRoot\Interop.csproj" -c Release
if ($LASTEXITCODE) { throw "Windows compilation failed" }
$cp = "$tools\json.jar;$Lib\kotlin-stdlib-1.9.24.jar"
$source = "$root\android\app\src\main\java\dev\clipbridge"
& $Java -cp "$Lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath $cp -d "$tools\test.jar" "$source\Wire.kt" "$source\StreamBridge.kt" "$source\Session.kt" "$source\Transfer.kt" "$PSScriptRoot\Interop.kt" "$PSScriptRoot\Duplex.kt"
if ($LASTEXITCODE) { throw "Kotlin compilation failed" }
& $Java -Xmx192m -cp "$tools\test.jar;$cp" dev.clipbridge.InteropKt $Dotnet "$PSScriptRoot\bin\Release\net10.0-windows10.0.17763.0\Interop.dll" $Large.IsPresent
if ($LASTEXITCODE) { throw "Interop failure" }

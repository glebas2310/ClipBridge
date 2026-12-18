param(
    [string]$Java = "$env:JAVA_HOME\bin\java.exe",
    [string]$Lib = "$PSScriptRoot\..\..\.tools\android\gradle-8.10.2\lib",
    [switch]$Large
)
$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$tools = Join-Path $root ".tools"
$source = Join-Path $root "android\app\src\main\java\dev\clipbridge"
New-Item -ItemType Directory -Force -Path $tools | Out-Null
if (!(Test-Path "$tools\json.jar")) {
    Invoke-WebRequest "https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar" -OutFile "$tools\json.jar"
}
if ((Get-FileHash "$tools\json.jar").Hash -ne "3EA61B2A06E31EDF1C91134FE9106B0EBB16628BE169F3DB75BC7A2B06B45796") { throw "org.json checksum" }
$cp = "$tools\json.jar;$Lib\kotlin-stdlib-1.9.24.jar"
& $Java -cp "$Lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath $cp -d "$tools\android-session-test.jar" "$source\Wire.kt" "$source\Session.kt" "$source\Transfer.kt" "$PSScriptRoot\SessionChecks.kt"
if ($LASTEXITCODE) { throw "Session test compilation failed" }
$mode = if ($Large) { "--large" } else { "--small" }
& $Java -Xmx128m -cp "$tools\android-session-test.jar;$cp" dev.clipbridge.SessionChecksKt $mode
if ($LASTEXITCODE) { throw "Session tests failed" }

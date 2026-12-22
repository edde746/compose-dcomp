# Runs harness suites (default: all) against freshly built native libraries. Uses the interactive desktop session, so
# it also works over SSH.
param(
    [string[]]$Suite = @("all"),
    [int]$TimeoutSec = 1200
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$arch = if ($env:PROCESSOR_ARCHITECTURE -eq "ARM64") { "arm64" } else { "x64" }
Set-Location $repo

$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { (Get-Command java -ErrorAction Stop).Source }

# A child process keeps the MSVC environment of the build script out of this one.
& (Get-Process -Id $PID).Path -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "build_native.ps1") -Arch $arch
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $repo "gradlew.bat") :harness:writeClasspath
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$cpFile = Join-Path $repo "harness\build\harness.classpath"
$nativeDir = Join-Path $repo "native\build\$arch"
$runScript = Join-Path $repo "harness\build\run_harness.ps1"

$runText = @"
Set-Location "$repo"
`$cp = Get-Content "$cpFile" -Raw -Encoding utf8
& "$java" --enable-native-access=ALL-UNNAMED "-Dcompose.dcomp.native.path=$nativeDir\dcomp_host.dll" "-Dcompose.dcomp.testkit.path=$nativeDir\dcomp_testkit.dll" -cp `$cp dev.composedcomp.harness.HarnessMainKt $($Suite -replace ',', ' ')
exit `$LASTEXITCODE
"@
[System.IO.File]::WriteAllText($runScript, $runText, [System.Text.UTF8Encoding]::new($true))

& (Join-Path $PSScriptRoot "run_interactive.ps1") -ScriptPath $runScript -LogPath (Join-Path $repo "harness\build\harness.log") -TimeoutSec $TimeoutSec
exit $LASTEXITCODE

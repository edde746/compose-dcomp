param(
    [string]$Suite = "m1",
    [int]$TimeoutSec = 180
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

# Resolve Gradle: prefer repo gradlew.bat, then gradle in PATH, then cached Gradle 9.8 wrapper dist
$gradle = Join-Path $repo "gradlew.bat"
if (-not (Test-Path $gradle)) {
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) {
        $gradle = $cmd.Source
    } else {
        $cached = Get-ChildItem -Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-9.*\*\gradle-9.*\bin\gradle.bat" -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cached) { $gradle = $cached.FullName }
    }
}
if (-not $gradle -or -not (Test-Path $gradle)) {
    throw "Could not find gradlew.bat or gradle on PATH."
}

# Resolve Java 25+
$java = $null
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $java = Join-Path $env:JAVA_HOME "bin\java.exe"
}
if (-not $java) {
    $jdk25 = Get-ChildItem -Path "C:\Program Files\Microsoft\jdk-25*\bin\java.exe", "C:\Program Files\Java\jdk-25*\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk25) { $java = $jdk25.FullName }
}
if (-not $java) {
    $java = (Get-Command java -ErrorAction Stop).Source
}

Set-Location $repo
& $gradle --no-daemon :harness:writeClasspath
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$cpFile = Join-Path $repo "harness\build\harness.classpath"
$dllPath = Join-Path $repo "native\build\dcomp_host.dll"
$runScript = Join-Path $repo "harness\build\_run_suite_$Suite.ps1"
$logPath = Join-Path $repo "harness\build\harness_$Suite.log"

@"
Set-Location "$repo"
`$cp = (Get-Content "$cpFile" -Raw).Trim()
& "$java" --enable-native-access=ALL-UNNAMED "-Dcompose.dcomp.native.path=$dllPath" -cp `$cp dev.composedcomp.harness.HarnessMainKt $Suite
exit `$LASTEXITCODE
"@ | Set-Content -Path $runScript -Encoding ascii

try {
    & (Join-Path $PSScriptRoot "run_interactive.ps1") -ScriptPath $runScript -LogPath $logPath -TimeoutSec $TimeoutSec
    exit $LASTEXITCODE
} finally {
    Remove-Item -Force -ErrorAction SilentlyContinue $runScript
    if ($Suite -eq "shelltheme" -or $Suite -eq "shelltheme-settings") {
        # From here, outside the interactive task a timeout ends: puts back the setting a killed run left changed.
        $cp = (Get-Content $cpFile -Raw).Trim()
        & $java --enable-native-access=ALL-UNNAMED "-Dcompose.dcomp.native.path=$dllPath" -cp $cp dev.composedcomp.harness.HarnessMainKt shelltheme-restore
    }
}

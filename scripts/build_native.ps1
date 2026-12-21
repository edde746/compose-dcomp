param(
    [string]$Config = "Release",
    [ValidateSet("x64", "arm64")][string]$Arch = "x64"
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$buildDir = Join-Path $repo "native\build"

# Locate Visual Studio 2022/2026 via vswhere.exe (Community, Pro, Enterprise, BuildTools)
$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vsInstall = $null
if (Test-Path $vswhere) {
    if ($Arch -eq "arm64") {
        $vsInstall = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.ARM64 -property installationPath
    }
    if (-not $vsInstall) {
        $vsInstall = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    }
}
if (-not $vsInstall) {
    $candidates = @(
        "C:\Program Files\Microsoft Visual Studio\2022\Community",
        "C:\Program Files\Microsoft Visual Studio\2022\Professional",
        "C:\Program Files\Microsoft Visual Studio\2022\Enterprise",
        "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools"
    )
    $vsInstall = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $vsInstall) {
    throw "Visual Studio C++ toolchain not found. Install Visual Studio with Desktop development with C++."
}

$vcvars = Join-Path $vsInstall "VC\Auxiliary\Build\vcvarsall.bat"
$hostIsArm64 = ($env:PROCESSOR_ARCHITECTURE -eq "ARM64")
$vcvarsArg = if ($Arch -eq "arm64") {
    if ($hostIsArm64) { "arm64" } else { "amd64_arm64" }
} else {
    if ($hostIsArm64) { "arm64_amd64" } else { "amd64" }
}
$envDump = cmd.exe /c "`"$vcvars`" $vcvarsArg >nul && set"
foreach ($line in $envDump) {
    if ($line -match "^([^=]+)=(.*)$") {
        [Environment]::SetEnvironmentVariable($matches[1], $matches[2], "Process")
    }
}

New-Item -ItemType Directory -Force $buildDir | Out-Null
$gen = if (Get-Command ninja -ErrorAction SilentlyContinue) { "Ninja" } else { "NMake Makefiles" }
$cmakeArgs = @("-S", (Join-Path $repo "native"), "-B", $buildDir, "-G", $gen, "-DCMAKE_BUILD_TYPE=$Config")
if (($Arch -eq "arm64") -and (-not $hostIsArm64)) {
    $cmakeArgs += @("-DCMAKE_SYSTEM_NAME=Windows", "-DCMAKE_SYSTEM_PROCESSOR=ARM64")
}
& cmake @cmakeArgs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& cmake --build $buildDir
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$isNativeHost = (($Arch -eq "arm64") -and $hostIsArm64) -or (($Arch -eq "x64") -and (-not $hostIsArm64))
if ($isNativeHost) {
    & ctest --test-dir $buildDir --output-on-failure --verbose
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$dll = Join-Path $buildDir "dcomp_host.dll"
if (-not (Test-Path $dll)) { throw "Missing $dll" }
Get-Item $dll | Select-Object FullName, Length, LastWriteTime

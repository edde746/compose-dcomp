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
    $vsInstall = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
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
$vcvarsArg = if ($Arch -eq "arm64") { "amd64_arm64" } else { "amd64" }
$envDump = cmd.exe /c "`"$vcvars`" $vcvarsArg >nul && set"
foreach ($line in $envDump) {
    if ($line -match "^([^=]+)=(.*)$") {
        [Environment]::SetEnvironmentVariable($matches[1], $matches[2], "Process")
    }
}

New-Item -ItemType Directory -Force $buildDir | Out-Null
$gen = if (Get-Command ninja -ErrorAction SilentlyContinue) { "Ninja" } else { "NMake Makefiles" }
& cmake -S (Join-Path $repo "native") -B $buildDir -G $gen "-DCMAKE_BUILD_TYPE=$Config"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& cmake --build $buildDir
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$dll = Join-Path $buildDir "dcomp_host.dll"
if (-not (Test-Path $dll)) { throw "Missing $dll" }
Get-Item $dll | Select-Object FullName, Length, LastWriteTime

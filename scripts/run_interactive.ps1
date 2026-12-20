param(
    [Parameter(Mandatory=$true)][string]$ScriptPath,
    [string]$LogPath = "",
    [int]$TimeoutSec = 180
)
$ErrorActionPreference = "Stop"

$repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if ([string]::IsNullOrWhiteSpace($LogPath)) {
    $LogPath = Join-Path $env:TEMP "compose-dcomp-run.log"
}
$logDir = Split-Path -Parent $LogPath
if ($logDir -and -not (Test-Path $logDir)) {
    New-Item -ItemType Directory -Force $logDir | Out-Null
}

$taskName = "ComposeDcompRun_" + ([Guid]::NewGuid().ToString("N").Substring(0, 8))
$exitFile = "$LogPath.exit"
if (Test-Path $LogPath) { Remove-Item $LogPath -Force }
if (Test-Path $exitFile) { Remove-Item $exitFile -Force }

$wrapper = Join-Path $logDir "_wrapper_$taskName.ps1"
@"
`$ErrorActionPreference = "Continue"
try {
    & "$ScriptPath" *> "$LogPath"
    `$code = `$LASTEXITCODE
    if (`$null -eq `$code) { `$code = 0 }
} catch {
    `$_ | Out-String | Add-Content "$LogPath"
    `$code = 1
}
Set-Content -Path "$exitFile" -Value `$code -NoNewline
"@ | Set-Content -Path $wrapper -Encoding ascii

$psExe = "C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe"
$tr = "`"$psExe`" -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$wrapper`""
$futureTime = (Get-Date).AddMinutes(10).ToString("HH:mm")
& schtasks.exe /Create /TN $taskName /TR $tr /SC ONCE /ST $futureTime /RL HIGHEST /IT /F | Out-Null
if ($LASTEXITCODE -ne 0) { throw "schtasks /Create failed" }

try {
    & schtasks.exe /Run /TN $taskName | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "schtasks /Run failed" }

    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while (-not (Test-Path $exitFile)) {
        if ($sw.Elapsed.TotalSeconds -gt $TimeoutSec) {
            & schtasks.exe /Query /TN $taskName /FO LIST /V
            & schtasks.exe /End /TN $taskName 2>$null | Out-Null
            if (Test-Path $LogPath) { Get-Content $LogPath }
            throw "Interactive task timed out after ${TimeoutSec}s"
        }
        Start-Sleep -Milliseconds 150
    }
    $code = [int](Get-Content $exitFile -Raw).Trim()
    if (Test-Path $LogPath) { Get-Content $LogPath }
    exit $code
} finally {
    & schtasks.exe /Delete /TN $taskName /F 2>$null | Out-Null
    Remove-Item $wrapper, $exitFile -Force -ErrorAction SilentlyContinue
}

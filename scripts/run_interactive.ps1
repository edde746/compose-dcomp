# Runs a script in the logged-on user's desktop session through a one-shot scheduled task, so that an SSH session can
# open real windows. Prints the script's output and returns its exit code.
param(
    [Parameter(Mandatory=$true)][string]$ScriptPath,
    [Parameter(Mandatory=$true)][string]$LogPath,
    [int]$TimeoutSec = 180
)
$ErrorActionPreference = "Stop"

$logDir = Split-Path -Parent $LogPath
New-Item -ItemType Directory -Force $logDir | Out-Null

$taskName = "ComposeDcompRun_" + ([Guid]::NewGuid().ToString("N").Substring(0, 8))
$exitFile = "$LogPath.exit"
$pidFile = "$LogPath.pid"
if (Test-Path $LogPath) { Remove-Item $LogPath -Force }
if (Test-Path $exitFile) { Remove-Item $exitFile -Force }
if (Test-Path $pidFile) { Remove-Item $pidFile -Force }

# schtasks /End stops only the wrapper and would leave the JVM it started running.
function Stop-ProcessTree([int]$ProcessId) {
    Get-CimInstance Win32_Process -Filter "ParentProcessId=$ProcessId" | ForEach-Object { Stop-ProcessTree $_.ProcessId }
    Stop-Process -Id $ProcessId -Force -ErrorAction SilentlyContinue
}

$wrapper = Join-Path $logDir "_wrapper_$taskName.ps1"
$wrapperText = @"
`$ErrorActionPreference = "Continue"
Set-Content -Path "$pidFile" -Value `$PID -NoNewline
try {
    & "$ScriptPath" *> "$LogPath"
    `$code = `$LASTEXITCODE
    if (`$null -eq `$code) { `$code = 0 }
} catch {
    `$_ | Out-String | Add-Content "$LogPath"
    `$code = 1
}
# Renamed into place so the waiting process never reads a half-written file
Set-Content -Path "$exitFile.tmp" -Value `$code -NoNewline
Move-Item "$exitFile.tmp" "$exitFile"
"@
# Windows PowerShell reads scripts as ANSI unless they carry a BOM
[System.IO.File]::WriteAllText($wrapper, $wrapperText, [System.Text.UTF8Encoding]::new($true))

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
            if (Test-Path $pidFile) { Stop-ProcessTree ([int](Get-Content $pidFile -Raw).Trim()) }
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
    Remove-Item $wrapper, $exitFile, $pidFile -Force -ErrorAction SilentlyContinue
}

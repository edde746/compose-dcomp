<#
Sets Settings > Personalization > Colors > "Choose your default Windows mode" (the taskbar's and Start's scheme,
SystemUsesLightTheme) to Light or Dark through UI Automation, as a user would with the mouse, then closes Settings.
"Choose your mode" is switched to Custom first when it isn't, which shows that setting; Custom is no setting of its own
(Settings shows it whenever the Windows and app modes differ), so "Choose your default app mode" stays as it is.

The harness's opt-in shelltheme-settings suite runs it, in the interactive session, on a test machine or account. It
finds controls by their automation IDs and the English names of their items.

It refuses to start while Settings runs in this session. The Settings it then drives is its own: the SystemSettings
process that shows the page it automates. That one it closes, and stops if it doesn't end, then waits for it to be gone;
any other is left alone. When it can't tell which one shows the page, it changes nothing, closes and stops none and fails.

With -Marker, it records there the Settings that may still write: "unknown" from before it opens Settings, then
"<pid>`t<start time>" once it knows the process. It removes the record once that process has ended (or, still unknown,
when no Settings runs): the harness puts nothing back while the record names a live one.
#>
param([Parameter(Mandatory = $true)][ValidateSet("Light", "Dark")][string]$Mode, [string]$Marker)
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$AE = [System.Windows.Automation.AutomationElement]
$Scope = [System.Windows.Automation.TreeScope]
$ColorModeId = "SystemSettings_Personalize_Color_ColorMode_ComboBox"
$WindowsModeName = "Choose your default Windows mode"
$ComboBox = [System.Windows.Automation.ControlType]::ComboBox

function Wait-For([scriptblock]$Probe, [string]$What, [int]$TimeoutMs = 15000) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.ElapsedMilliseconds -lt $TimeoutMs) {
        $r = & $Probe
        if ($r) { return $r }
        Start-Sleep -Milliseconds 200
    }
    throw "timed out after ${TimeoutMs}ms waiting for $What"
}

function Find-Descendant($Root, $Property, [string]$Value, $Type = $null) {
    $condition = New-Object System.Windows.Automation.PropertyCondition($Property, $Value)
    if ($Type) {
        $condition = New-Object System.Windows.Automation.AndCondition($condition, (New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty, $Type)))
    }
    $Root.FindFirst($Scope::Descendants, $condition)
}

function Get-Selected($Combo) {
    (($Combo.GetCurrentPattern([System.Windows.Automation.SelectionPattern]::Pattern)).Current.GetSelection() | ForEach-Object { $_.Current.Name }) -join ","
}

function Select-Item($Combo, [string]$Item) {
    if ((Get-Selected $Combo) -eq $Item) { return }
    $expand = $Combo.GetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern)
    $expand.Expand()
    $entry = Wait-For { Find-Descendant $Combo $AE::NameProperty $Item } "the item '$Item' of '$($Combo.Current.Name)'" 5000
    $entry.GetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern).Select()
    try { $expand.Collapse() } catch { }
    Wait-For { (Get-Selected $Combo) -eq $Item } "'$($Combo.Current.Name)' to show '$Item'" 5000 | Out-Null
}

$session = (Get-Process -Id $PID).SessionId
function Get-Settings { @(Get-Process -Name SystemSettings -ErrorAction SilentlyContinue | Where-Object { $_.SessionId -eq $session }) }
$open = Get-Settings
if ($open.Count -gt 0) {
    throw "Settings is already running (pid $(($open | ForEach-Object Id) -join ', ')): close it and run again; nothing was changed"
}

$window = $null
$owned = $null
$failed = $null
function Set-Marker([string]$Text) { if ($Marker) { Set-Content -NoNewline -Encoding ascii -Path $Marker -Value $Text } }
function Remove-Marker { if ($Marker) { Remove-Item -Force -ErrorAction SilentlyContinue $Marker } }
Set-Marker "unknown"
Start-Process "ms-settings:colors"
try {
    $window = Wait-For {
        $AE::RootElement.FindAll($Scope::Children, [System.Windows.Automation.Condition]::TrueCondition) |
            Where-Object { $_.Current.ClassName -eq "ApplicationFrameWindow" -and $_.Current.Name -eq "Settings" } | Select-Object -First 1
    } "the Settings window"
    $colorMode = Wait-For { Find-Descendant $window $AE::AutomationIdProperty $ColorModeId } "Settings > Personalization > Colors"
    # The process that provides the page's controls: the instance this script drives.
    $owned = Get-Process -Id $colorMode.Current.ProcessId -ErrorAction SilentlyContinue
    if (-not $owned -or $owned.ProcessName -ne "SystemSettings") {
        $owned = $null
        throw "can't tell which Settings shows the page (pid $($colorMode.Current.ProcessId)): nothing was changed"
    }
    Set-Marker "$($owned.Id)`t$($owned.StartTime.ToUniversalTime().ToString('o'))"
    Write-Output "Choose your mode: $(Get-Selected $colorMode)"
    $windowsMode = Find-Descendant $window $AE::NameProperty $WindowsModeName $ComboBox
    if (-not $windowsMode) {
        Select-Item $colorMode "Custom"
        Write-Output "Choose your mode: Custom (shows '$WindowsModeName')"
        $windowsMode = Wait-For { Find-Descendant $window $AE::NameProperty $WindowsModeName $ComboBox } "'$WindowsModeName'"
    }
    $was = Get-Selected $windowsMode
    Select-Item $windowsMode $Mode
    Write-Output "${WindowsModeName}: $was -> $(Get-Selected $windowsMode)"
} catch {
    $failed = $_
    throw
} finally {
    # Closed, and waited for until its process is gone: Settings writes some of its state (Themes' "Pre-High Contrast
    # Scheme") as it ends, and the suite puts that back only after.
    # (The window belongs to ApplicationFrameHost; Settings' own process is SystemSettings.) Only the instance that
    # showed the page is waited for, or stopped; one opened since is never touched.
    # A window whose process this script can't name is left alone.
    if ($owned) {
        if ($window) { $window.GetCurrentPattern([System.Windows.Automation.WindowPattern]::Pattern).Close() }
        if (-not $owned.WaitForExit(20000)) {
            Stop-Process -Id $owned.Id -Force
            Write-Output "the Settings this script drove (pid $($owned.Id)) didn't end within 20 s of closing: stopped it"
            # Stop-Process returns before the process is gone; the suite puts the side effects back only after.
            if (-not $owned.WaitForExit(10000)) { throw "the Settings this script drove (pid $($owned.Id)) is still running 10 s after it was stopped" }
        }
        Remove-Marker
    } elseif ((Get-Settings).Count -eq 0) {
        Remove-Marker
    } else {
        $message = "Settings is running (pid $((Get-Settings | ForEach-Object Id) -join ', ')), and this script can't tell whether it is the one it opened: not stopped"
        if ($failed) { Write-Output $message } else { throw $message }
    }
}

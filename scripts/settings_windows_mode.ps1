<#
Sets Settings > Personalization > Colors > "Choose your default Windows mode" (the taskbar's and Start's scheme,
SystemUsesLightTheme) to Light or Dark through UI Automation, as a user would with the mouse, then closes Settings.
"Choose your mode" is switched to Custom first when it isn't, which shows that setting; Custom is no setting of its own
(Settings shows it whenever the Windows and app modes differ), so "Choose your default app mode" stays as it is.

The harness's opt-in shelltheme-settings suite runs it, in the interactive session, on a test machine or account. It
finds controls by their automation IDs and the English names of their items.

It refuses to start while Settings runs in this session, so the Settings it opens is its own: that is the only one it
closes, and stops if it doesn't end.
#>
param([Parameter(Mandatory = $true)][ValidateSet("Light", "Dark")][string]$Mode)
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
Start-Process "ms-settings:colors"
try {
    $window = Wait-For {
        $AE::RootElement.FindAll($Scope::Children, [System.Windows.Automation.Condition]::TrueCondition) |
            Where-Object { $_.Current.ClassName -eq "ApplicationFrameWindow" -and $_.Current.Name -eq "Settings" } | Select-Object -First 1
    } "the Settings window"
    $colorMode = Wait-For { Find-Descendant $window $AE::AutomationIdProperty $ColorModeId } "Settings > Personalization > Colors"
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
} finally {
    # Closed, and waited for until its process is gone: Settings writes some of its state (Themes' "Pre-High Contrast
    # Scheme") as it ends, and the suite puts that back only after.
    # (The window belongs to ApplicationFrameHost; Settings' own process is SystemSettings.) No Settings ran in this
    # session before this script started one, so the one running now is that one.
    if ($window) { $window.GetCurrentPattern([System.Windows.Automation.WindowPattern]::Pattern).Close() }
    foreach ($p in Get-Settings) {
        if (-not $p.WaitForExit(20000)) { Stop-Process -Id $p.Id -Force; Write-Output "the Settings this script started (pid $($p.Id)) didn't end within 20 s of closing: stopped it" }
    }
}

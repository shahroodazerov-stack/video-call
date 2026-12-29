#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Configures a Windows 10/11 laptop so aether-server stays online with the lid closed.
.DESCRIPTION
    Creates and activates a dedicated, reversible power plan ("Aether Laptop Server") cloned
    from the current plan, records the original plan GUID so restore-laptop-power.ps1 can
    undo every change in one command, disables lid-close sleep, sleep/hibernate timers, and
    NIC/Wi-Fi power-saving drops, enables Modern Standby network connectivity and Away Mode,
    and caps maximum CPU state to keep closed-lid thermals safe.

    Optionally registers a hidden boot Scheduled Task (with NTFS ACL lockdown on the data and
    env directory) and creates Windows Defender Firewall inbound rules.
.EXAMPLE
    .\setup-laptop-server.ps1
.EXAMPLE
    .\setup-laptop-server.ps1 -InstallTask -OpenFirewall -MaxCpuAc 80 -MaxCpuDc 60
#>
[CmdletBinding()]
param(
    [string]$SchemeName = "Aether Laptop Server",
    [ValidateRange(20, 100)]
    [int]$MaxCpuAc = 80,
    [ValidateRange(20, 100)]
    [int]$MaxCpuDc = 60,
    [ValidateRange(0, 3600)]
    [int]$DisplayTimeoutSecs = 60,
    [switch]$InstallTask,
    [switch]$LockPermissions,
    [string]$BinaryPath = "C:\ProgramData\Aether\bin\aether-server.exe",
    [string]$EnvFile = "C:\ProgramData\Aether\aether.env",
    [string]$DataDir = "C:\ProgramData\Aether\data",
    [switch]$OpenFirewall,
    [int[]]$TcpPorts = @(443, 3478),
    [int[]]$UdpPorts = @(443, 3478)
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$StateDir = Join-Path $env:ProgramData "Aether"
$PrevPlanFile = Join-Path $StateDir "previous-power-plan.txt"
$TaskName = "AetherServer"

New-Item -ItemType Directory -Path $StateDir -Force | Out-Null

function Get-ActivePowerSchemeGuid {
    $out = (& powercfg /getactivescheme) -join "`n"
    if ($out -match '([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})') {
        return $Matches[1].ToLowerInvariant()
    }
    throw "Could not determine active Windows power scheme GUID from: $out"
}

function Find-SchemeGuidByName([string]$Name) {
    $escaped = [regex]::Escape($Name)
    foreach ($line in (& powercfg /list)) {
        if ($line -match "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\s+\($escaped\)") {
            return $Matches[1].ToLowerInvariant()
        }
    }
    return $null
}

function Set-PowerIndex {
    param(
        [string]$SchemeGuid,
        [string]$SubgroupGuid,
        [string]$SettingGuid,
        [int]$AcValue,
        [int]$DcValue,
        [string]$Label,
        [bool]$Optional = $false
    )
    & powercfg /setacvalueindex $SchemeGuid $SubgroupGuid $SettingGuid $AcValue 2>$null | Out-Null
    $acExit = $LASTEXITCODE
    & powercfg /setdcvalueindex $SchemeGuid $SubgroupGuid $SettingGuid $DcValue 2>$null | Out-Null
    $dcExit = $LASTEXITCODE
    if ($acExit -ne 0 -or $dcExit -ne 0) {
        if ($Optional) {
            Write-Host "  [skip] $Label (not exposed by this laptop's firmware/policy)" -ForegroundColor DarkYellow
        } else {
            Write-Warning "Failed to set $Label (AC exit=$acExit, DC exit=$dcExit)"
        }
    } else {
        Write-Host "  [ok]   $Label (AC=$AcValue, DC=$DcValue)" -ForegroundColor Green
    }
}

Write-Host "==> Configuring Windows power plan for closed-lid Aether server..." -ForegroundColor Cyan

$currentGuid = Get-ActivePowerSchemeGuid
$targetGuid = Find-SchemeGuidByName $SchemeName

if (-not $targetGuid) {
    if (-not (Test-Path $PrevPlanFile)) {
        Set-Content -Path $PrevPlanFile -Value $currentGuid -Encoding ASCII -NoNewline
        Write-Host "  Saved original power plan GUID ($currentGuid) to $PrevPlanFile"
    }
    $dupOut = (& powercfg /duplicatescheme $currentGuid) -join "`n"
    if ($dupOut -notmatch '([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})') {
        throw "Failed to clone power scheme from ${currentGuid}: $dupOut"
    }
    $targetGuid = $Matches[1].ToLowerInvariant()
    & powercfg /changename $targetGuid $SchemeName "Keeps Aether server online with lid closed (reversible via restore-laptop-power.ps1)" | Out-Null
    Write-Host "  Created dedicated power scheme '$SchemeName' ($targetGuid)"
} else {
    if (-not (Test-Path $PrevPlanFile) -and $currentGuid -ne $targetGuid) {
        Set-Content -Path $PrevPlanFile -Value $currentGuid -Encoding ASCII -NoNewline
        Write-Host "  Saved original power plan GUID ($currentGuid) to $PrevPlanFile"
    }
    Write-Host "  Updating existing power scheme '$SchemeName' ($targetGuid)"
}

# Standard Windows power subgroup & setting GUIDs (powrprof.h)
$SUB_BUTTONS   = "4f971e89-eebd-4455-a8de-9e59040e7347"
$LIDACTION     = "5ca83367-6e45-459f-a27b-476b1d01c936"

$SUB_SLEEP     = "238c9fa8-0aad-41ed-83f4-97be242c8f20"
$STANDBYIDLE   = "29f6c1db-86da-48c5-9fdb-f2b67b1f44da"
$HIBERNATEIDLE = "9d7815a6-7ee4-497e-8888-515a05f02364"
$UNATTEND      = "7bc4a2f9-d8fc-4469-b07b-33eb785aaca0"
$HYBRIDSLEEP   = "94ac6d29-73ce-41a6-809f-6363ba21b47e"
$AWAYMODE      = "25dfa149-5dd1-4736-b5ab-e8a37b5b8187"
$S0_NETWORK    = "f15576e8-98b7-4186-b944-eafa664402d9"

$SUB_VIDEO     = "7516b95f-f776-4464-8c53-06167f40cc99"
$VIDEOIDLE     = "3c0bc021-c8a8-4e07-a973-6b14cbcb2b7e"

$SUB_PROCESSOR = "54533251-82be-4824-96c1-47b60b740d00"
$PROCTHROTTLE  = "bc5038f7-23e0-4960-96da-33abaf5935ec"

$SUB_WIFI      = "19cbb8fa-5279-450e-9fac-8a3d5fedd0c1"
$WIFI_POWER    = "12bbebe6-58d6-4636-95bb-3217ef867c1a"

Set-PowerIndex $targetGuid $SUB_BUTTONS   $LIDACTION     0 0 "Lid close action = Do nothing"
Set-PowerIndex $targetGuid $SUB_SLEEP     $STANDBYIDLE   0 0 "Sleep timeout = Never"
Set-PowerIndex $targetGuid $SUB_SLEEP     $HIBERNATEIDLE 0 0 "Hibernate timeout = Never"
Set-PowerIndex $targetGuid $SUB_SLEEP     $UNATTEND      0 0 "Unattended sleep timeout = Never" $true
Set-PowerIndex $targetGuid $SUB_SLEEP     $HYBRIDSLEEP   0 0 "Hybrid sleep = Off" $true
Set-PowerIndex $targetGuid $SUB_SLEEP     $AWAYMODE      1 1 "Allow Away Mode = Enabled" $true
Set-PowerIndex $targetGuid $SUB_SLEEP     $S0_NETWORK    1 1 "Modern Standby network connectivity = Enabled" $true
Set-PowerIndex $targetGuid $SUB_VIDEO     $VIDEOIDLE     $DisplayTimeoutSecs $DisplayTimeoutSecs "Display off timeout (seconds)"
Set-PowerIndex $targetGuid $SUB_PROCESSOR $PROCTHROTTLE  $MaxCpuAc $MaxCpuDc "Max processor state (%)" $true
Set-PowerIndex $targetGuid $SUB_WIFI      $WIFI_POWER    0 0 "Wireless adapter power saving = Max performance" $true

& powercfg /setactive $targetGuid | Out-Null
Write-Host "  Activated power scheme '$SchemeName'." -ForegroundColor Green

Write-Host "==> Disabling NIC power-off saving on physical network adapters..." -ForegroundColor Cyan
$nicUpdated = 0
try {
    $adapters = Get-NetAdapter -Physical -ErrorAction SilentlyContinue
    foreach ($nic in $adapters) {
        try {
            $pm = Get-CimInstance -Namespace root\wmi -ClassName MSPower_DeviceEnable -ErrorAction SilentlyContinue |
                Where-Object { $_.InstanceName -like "*$($nic.PnPDeviceID)*" }
            foreach ($item in $pm) {
                if ($item.Enable -ne $false) {
                    $item.Enable = $false
                    Set-CimInstance -InputObject $item -ErrorAction SilentlyContinue | Out-Null
                    $nicUpdated++
                }
            }
        } catch {
            # Some virtual/S0ix NIC drivers do not expose MSPower_DeviceEnable.
        }
    }
    Write-Host "  Updated $nicUpdated adapter power-management setting(s)."
} catch {
    Write-Host "  [skip] Could not query NIC WMI power management: $($_.Exception.Message)" -ForegroundColor DarkYellow
}

if ($InstallTask -or $LockPermissions) {
    Write-Host "==> Applying NTFS ACL lockdown on $StateDir and $DataDir..." -ForegroundColor Cyan
    New-Item -ItemType Directory -Path $DataDir -Force | Out-Null
    foreach ($dir in @($StateDir, $DataDir) | Select-Object -Unique) {
        & icacls $dir /inheritance:r /grant:r "SYSTEM:(OI)(CI)F" "Administrators:(OI)(CI)F" | Out-Null
    }
    Write-Host "  Restricted $StateDir and $DataDir to SYSTEM and Administrators." -ForegroundColor Green
}

if ($InstallTask) {
    Write-Host "==> Installing boot Scheduled Task '$TaskName'..." -ForegroundColor Cyan
    $launcherDest = Join-Path $StateDir "start-aether.ps1"
    $launcherSrc = Join-Path $PSScriptRoot "start-aether.ps1"
    if (Test-Path $launcherSrc) {
        Copy-Item -Path $launcherSrc -Destination $launcherDest -Force
    } elseif (-not (Test-Path $launcherDest)) {
        throw "start-aether.ps1 not found beside this script or at $launcherDest"
    }

    $logFile = Join-Path $StateDir "logs\aether-server.log"
    $argList = "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$launcherDest`" -BinaryPath `"$BinaryPath`" -EnvFile `"$EnvFile`" -LogFile `"$logFile`""
    $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument $argList
    $trigger = New-ScheduledTaskTrigger -AtStartup
    $principal = New-ScheduledTaskPrincipal -UserId "SYSTEM" -LogonType ServiceAccount -RunLevel Highest
    $settings = New-ScheduledTaskSettingsSet `
        -AllowStartIfOnBatteries `
        -DontStopIfGoingOnBatteries `
        -StartWhenAvailable `
        -ExecutionTimeLimit ([TimeSpan]::Zero) `
        -RestartCount 999 `
        -RestartInterval (New-TimeSpan -Minutes 1) `
        -MultipleInstances IgnoreNew

    Register-ScheduledTask `
        -TaskName $TaskName `
        -Action $action `
        -Trigger $trigger `
        -Principal $principal `
        -Settings $settings `
        -Description "Runs Aether Rust server (aether-server.exe) continuously in closed-lid standby mode." `
        -Force | Out-Null

    Write-Host "  Registered Scheduled Task '$TaskName' (runs at boot as SYSTEM, battery-safe, auto-restart on failure)." -ForegroundColor Green
    Write-Host "  Start now with: Start-ScheduledTask -TaskName $TaskName"
}

if ($OpenFirewall) {
    Write-Host "==> Configuring Windows Defender Firewall inbound rules..." -ForegroundColor Cyan
    foreach ($p in $TcpPorts) {
        $ruleName = "Aether Server TCP $p"
        Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
        New-NetFirewallRule -DisplayName $ruleName -Direction Inbound -Action Allow -Protocol TCP -LocalPort $p -Profile Any | Out-Null
        Write-Host "  [ok] Allowed inbound TCP/$p" -ForegroundColor Green
    }
    foreach ($p in $UdpPorts) {
        $ruleName = "Aether Server UDP $p"
        Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
        New-NetFirewallRule -DisplayName $ruleName -Direction Inbound -Action Allow -Protocol UDP -LocalPort $p -Profile Any | Out-Null
        Write-Host "  [ok] Allowed inbound UDP/$p" -ForegroundColor Green
    }
}

Write-Host ""
Write-Host "Done! Keep the laptop's exhaust vents unobstructed when running closed-lid." -ForegroundColor Cyan
Write-Host "Verify active wake lock while aether-server.exe is running:  powercfg /requests"
Write-Host "Restore original laptop power settings at any time:          .\restore-laptop-power.ps1"

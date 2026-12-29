#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Restores the laptop's original Windows power plan saved by setup-laptop-server.ps1.
.DESCRIPTION
    Switches back to the original power scheme recorded in C:\ProgramData\Aether\previous-power-plan.txt
    (or Windows Balanced if absent), removes the cloned "Aether Laptop Server" power scheme,
    re-enables physical NIC power management, and optionally (-RemoveAll) removes the
    AetherServer Scheduled Task and Windows Defender Firewall rules.
.EXAMPLE
    .\restore-laptop-power.ps1
.EXAMPLE
    .\restore-laptop-power.ps1 -RemoveAll
#>
[CmdletBinding()]
param(
    [string]$SchemeName = "Aether Laptop Server",
    [switch]$KeepScheme,
    [switch]$RemoveAll
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$StateDir = Join-Path $env:ProgramData "Aether"
$PrevPlanFile = Join-Path $StateDir "previous-power-plan.txt"
$BalancedGuid = "381b4222-f694-41f0-9685-ff5bb260df2e"
$TaskName = "AetherServer"

function Find-SchemeGuidByName([string]$Name) {
    $escaped = [regex]::Escape($Name)
    foreach ($line in (& powercfg /list)) {
        if ($line -match "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\s+\($escaped\)") {
            return $Matches[1].ToLowerInvariant()
        }
    }
    return $null
}

Write-Host "==> Restoring original Windows laptop power plan..." -ForegroundColor Cyan

$restoreGuid = $BalancedGuid
if (Test-Path -LiteralPath $PrevPlanFile) {
    $saved = (Get-Content -LiteralPath $PrevPlanFile -Raw).Trim()
    if ($saved -match '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$') {
        $restoreGuid = $saved.ToLowerInvariant()
    }
}

& powercfg /setactive $restoreGuid 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Warning "Saved power plan ($restoreGuid) was not found; falling back to Windows Balanced ($BalancedGuid)."
    & powercfg /setactive $BalancedGuid | Out-Null
    $restoreGuid = $BalancedGuid
}
Write-Host "  Activated power plan: $restoreGuid" -ForegroundColor Green

$aetherGuid = Find-SchemeGuidByName $SchemeName
if ($aetherGuid -and -not $KeepScheme -and $aetherGuid -ne $restoreGuid) {
    & powercfg /delete $aetherGuid | Out-Null
    Write-Host "  Removed power scheme '$SchemeName' ($aetherGuid)." -ForegroundColor Green
}

if (Test-Path -LiteralPath $PrevPlanFile) {
    Remove-Item -LiteralPath $PrevPlanFile -Force
}

Write-Host "==> Re-enabling NIC power management on physical adapters..." -ForegroundColor Cyan
try {
    $adapters = Get-NetAdapter -Physical -ErrorAction SilentlyContinue
    foreach ($nic in $adapters) {
        try {
            $pm = Get-CimInstance -Namespace root\wmi -ClassName MSPower_DeviceEnable -ErrorAction SilentlyContinue |
                Where-Object { $_.InstanceName -like "*$($nic.PnPDeviceID)*" }
            foreach ($item in $pm) {
                if ($item.Enable -ne $true) {
                    $item.Enable = $true
                    Set-CimInstance -InputObject $item -ErrorAction SilentlyContinue | Out-Null
                }
            }
        } catch {
            # Ignore drivers that do not expose MSPower_DeviceEnable.
        }
    }
} catch {
    # Non-fatal on restricted adapters.
}

if ($RemoveAll) {
    Write-Host "==> Removing AetherServer Scheduled Task and Firewall rules..." -ForegroundColor Cyan
    $existingTask = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    if ($existingTask) {
        Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
        Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
        Write-Host "  Removed Scheduled Task '$TaskName'." -ForegroundColor Green
    }
    $rules = Get-NetFirewallRule -DisplayName "Aether Server *" -ErrorAction SilentlyContinue
    if ($rules) {
        $rules | Remove-NetFirewallRule
        Write-Host "  Removed $($rules.Count) Windows Firewall rule(s)." -ForegroundColor Green
    }
}

Write-Host "Done! Normal laptop lid-close and sleep behavior has been restored." -ForegroundColor Cyan

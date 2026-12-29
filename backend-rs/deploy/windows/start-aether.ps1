<#
.SYNOPSIS
    Loads AETHER_* environment variables from an env file and launches aether-server.exe.
.DESCRIPTION
    Used both for interactive foreground runs and by the Windows Scheduled Task registered
    by setup-laptop-server.ps1. Preserves aether-server.exe's exit code so Task Scheduler
    restarts only on failure (exit != 0) and respects clean low-battery shutdowns (exit 0).
.EXAMPLE
    .\start-aether.ps1 -BinaryPath .\target\release\aether-server.exe -EnvFile .\aether.env
#>
[CmdletBinding()]
param(
    [string]$BinaryPath = "C:\ProgramData\Aether\bin\aether-server.exe",
    [string]$EnvFile = "C:\ProgramData\Aether\aether.env",
    [string]$LogFile = "",
    [int]$MaxLogBytes = 20971520
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $BinaryPath)) {
    Write-Error "aether-server binary not found at: $BinaryPath"
    exit 1
}

if ($EnvFile -and (Test-Path -LiteralPath $EnvFile)) {
    foreach ($rawLine in (Get-Content -LiteralPath $EnvFile)) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrEmpty($line) -or $line.StartsWith("#")) {
            continue
        }
        $eq = $line.IndexOf("=")
        if ($eq -lt 1) {
            continue
        }
        $key = $line.Substring(0, $eq).Trim()
        $val = $line.Substring($eq + 1).Trim()
        if ($val.Length -ge 2) {
            if (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'"))) {
                $val = $val.Substring(1, $val.Length - 2)
            }
        }
        [Environment]::SetEnvironmentVariable($key, $val, "Process")
    }
} elseif ($EnvFile) {
    Write-Warning "Environment file not found at $EnvFile; starting with inherited environment."
}

if (-not [string]::IsNullOrWhiteSpace($LogFile)) {
    $logDir = Split-Path -Parent $LogFile
    if ($logDir) {
        New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    }
    if ((Test-Path -LiteralPath $LogFile) -and ((Get-Item -LiteralPath $LogFile).Length -ge $MaxLogBytes)) {
        Move-Item -LiteralPath $LogFile -Destination "$LogFile.1" -Force
    }
    & $BinaryPath *>> $LogFile
} else {
    & $BinaryPath
}

exit $LASTEXITCODE

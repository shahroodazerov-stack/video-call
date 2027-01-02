# Windows PowerShell 5.1. Invoked directly from the embedded copy in the EXE.
# Never modify the user's original plan or disable critical battery actions.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$cfg = Join-Path $env:SystemRoot 'System32\powercfg.exe'
$dir = Join-Path $env:LOCALAPPDATA 'Payamresan'
$state = Join-Path $dir 'power.json'
$owner = Get-Process -Id ([int]$env:PAYAM_PARENT)
$stop = Join-Path $dir ('restore-' + $owner.Id)
$guidPattern = '[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}'
function Invoke-Power {
    $lines = & $cfg @args 2>&1
    if ($LASTEXITCODE -ne 0) { throw ('powercfg failed on ' + $args[0]) }
    return ($lines -join ' ')
}
function Active-Plan {
    $line = Invoke-Power /getactivescheme
    if ($line -notmatch $guidPattern) {throw 'Active plan unavailable'}
    return $Matches[0].ToLowerInvariant()
}
function Restore-Plan {
    if (!(Test-Path -LiteralPath $state)) { return }
    $saved = Get-Content -Raw -LiteralPath $state | ConvertFrom-Json
    $previous = ([guid]$saved.previous).ToString()
    $clone = ([guid]$saved.clone).ToString()
    if ($previous -eq $clone) {throw 'Invalid state'}
    if ((Active-Plan) -eq $clone) {
        Invoke-Power /setactive $previous | Out-Null
        if ((Active-Plan) -ne $previous) {throw 'Restore failed'}
    }
    $list = Invoke-Power /list
    if ($list -match ([regex]::Escape($clone) + '\s+\(Payamresan Server\)')) {
        Invoke-Power /delete $clone | Out-Null
    }
    Remove-Item -LiteralPath $state -Force
}
$own = $false
try {
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    Restore-Plan
    if (Test-Path -LiteralPath $stop) {Remove-Item -LiteralPath $stop -Force}
    $prev = Active-Plan
    $new = [guid]::NewGuid().ToString()
    $tmp = $state + '.tmp'
    @{previous=$prev;clone=$new} | ConvertTo-Json -Compress | Set-Content -LiteralPath $tmp -Encoding ASCII
    Move-Item -LiteralPath $tmp -Destination $state -Force
    $own = $true
    Invoke-Power /duplicatescheme $prev $new | Out-Null
    Invoke-Power /changename $new 'Payamresan Server' | Out-Null
    $buttons = '4f971e89-eebd-4455-a8de-9e59040e7347'
    $sleep = '238c9fa8-0aad-41ed-83f4-97be242c8f20'
    $lid = '5ca83367-6e45-459f-a27b-476b1d01c936'
    $suspend = '29f6c1db-86da-48c5-9fdb-f2b67b1f44da'
    $hibernate = '9d7815a6-7ee4-497e-8888-515a05f02364'
    $partial = $false
    foreach ($mode in @('/setacvalueindex','/setdcvalueindex')) {
        Invoke-Power $mode $new $buttons $lid 0 | Out-Null
        try {Invoke-Power $mode $new $sleep $suspend 0 | Out-Null} catch {$partial = $true}
        try {Invoke-Power $mode $new $sleep $hibernate 0 | Out-Null} catch {$partial = $true}
    }
    Invoke-Power /setactive $new | Out-Null
    if ((Active-Plan) -ne $new) {throw 'Activation failed'}
    if ($partial) {Write-Output 'partial'} else {Write-Output 'active'}
    # A separate process owns the plan. It also restores on unexpected app exit.
    $ticks = 0
    while (!$owner.WaitForExit(500)) {
        if (Test-Path -LiteralPath $stop) {break}
        $ticks++
        if (($ticks % 60) -eq 0 -and (Active-Plan) -ne $new) {break}
    }
} catch {
    Write-Output 'failed'
} finally {
    if ($own) {
        try {Restore-Plan; Write-Output 'restored'} catch {Write-Output 'restore-error'}
    }
    if (Test-Path -LiteralPath $stop) {Remove-Item -LiteralPath $stop -Force}
}

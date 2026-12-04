# Sync Chaoxing coursework into the running workbench: one command instead of two.
#
# It does the two things that used to be separate manual steps:
#   1 scan   tools/chaoxing-reader/scan.py  -> a jsonl file (needs the logged-in browser profile)
#   2 import tools/import-scan.py <port> <file> -> posts into the workbench's coursework store
#
# ASCII-only on purpose (a BOM-less .ps1 with Chinese comments breaks on ANSI
# code pages). The Chinese walkthrough lives in the user manual.
#
# Usage
#   .\tools\Sync-Coursework.ps1 -Port 56001                  # scan then import
#   .\tools\Sync-Coursework.ps1 -Port 56001 -SkipScan -Jsonl C:\temp\lt-scan.jsonl
#   .\tools\Sync-Coursework.ps1 -Port 56001 -All             # include already-submitted ones
param(
    [Parameter(Mandatory = $true)][int]$Port,
    [string]$Jsonl = '',
    [switch]$SkipScan,
    [switch]$All,
    [string]$Courses = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot

function Find-Python {
    foreach ($candidate in @('C:\Python314\python.exe', 'python')) {
        $previous = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try { $raw = (& $candidate --version 2>&1 | Out-String) } catch { $raw = '' }
        finally { $ErrorActionPreference = $previous }
        if ($raw -match 'Python 3') { return $candidate }
    }
    throw 'No Python 3 found. Install it or put python on PATH.'
}

function Invoke-Captured([string]$commandLine, [string]$log) {
    & cmd /c "$commandLine > `"$log`" 2>&1"
    return $LASTEXITCODE
}

$python = Find-Python
if (-not $Jsonl) { $Jsonl = Join-Path $env:TEMP 'lifetwin-sync-scan.jsonl' }

# The workbench must already be running: the import posts through its API.
$alive = $false
try {
    $probe = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}/api/coursework" -f $Port) -TimeoutSec 5 -UseBasicParsing
    $alive = $probe.StatusCode -eq 200
} catch {
    $alive = $false
}
if (-not $alive) {
    Write-Host ("[FAIL] workbench is not answering on port {0}." -f $Port)
    Write-Host '       Start it first (.\Open-Workbench.ps1 or .\lifetwin.ps1 workbench <dir>), then rerun.'
    exit 1
}
Write-Host ("[ OK ] workbench answering on port {0}" -f $Port)

if (-not $SkipScan) {
    Write-Host '[ .. ] scanning Chaoxing in the logged-in browser profile (this takes a few minutes)'
    $scanLog = Join-Path $env:TEMP 'lifetwin-sync-scan.log'
    $target = if ($Courses) { $Courses } else { 'all' }
    $scanCmd = '"' + $python + '" -X utf8 "' +
        (Join-Path $root 'tools\chaoxing-reader\scan.py') + '" "' + $target + '"'
    $scanCode = Invoke-Captured $scanCmd $scanLog
    if ($scanCode -ne 0) {
        Write-Host ("[FAIL] scan exited {0}; log: {1}" -f $scanCode, $scanLog)
        Write-Host '       Most common cause: the saved browser session expired. Log in again in the'
        Write-Host '       coursework browser profile, then rerun.'
        exit 1
    }
    Copy-Item $scanLog $Jsonl -Force
    $count = (Get-Content $Jsonl -ErrorAction SilentlyContinue | Measure-Object).Count
    Write-Host ("[ OK ] scan wrote {0} lines to {1}" -f $count, $Jsonl)
} else {
    if (-not (Test-Path $Jsonl)) {
        Write-Host ("[FAIL] jsonl not found: {0}" -f $Jsonl)
        exit 1
    }
    Write-Host ("[ OK ] reusing existing scan: {0}" -f $Jsonl)
}

Write-Host '[ .. ] importing into the coursework store'
$importLog = Join-Path $env:TEMP 'lifetwin-sync-import.log'
$importCmd = '"' + $python + '" -X utf8 "' +
    (Join-Path $root 'tools\import-scan.py') + '" ' + $Port + ' "' + $Jsonl + '"'
if ($All) { $importCmd += ' --all' }
$importCode = Invoke-Captured $importCmd $importLog
# The import tool prints Chinese; read it as UTF-8 or the console shows mojibake.
Get-Content $importLog -Encoding UTF8 -ErrorAction SilentlyContinue |
    Select-Object -Last 6 | ForEach-Object { '       ' + $_ }
if ($importCode -ne 0) {
    Write-Host ("[FAIL] import exited {0}; log: {1}" -f $importCode, $importLog)
    exit 1
}
Write-Host '[ OK ] coursework store updated'
Write-Host ''
Write-Host 'Next: ask the agent "look at what coursework is still unsubmitted" (it uses coursework_list),'
Write-Host 'or run the workflow coursework-pending.'

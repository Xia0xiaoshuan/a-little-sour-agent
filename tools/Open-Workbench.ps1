# Open the workbench: start it on demand and open the browser at the URL it reports.
# NOTE: keep this file ASCII-only. Windows PowerShell reads a BOM-less .ps1 as ANSI,
# so non-ASCII comments break parsing on some machines.
#
#   .\tools\Open-Workbench.ps1            normal launch
#   .\tools\Open-Workbench.ps1 -Check     run the product self-check first, then launch
#   .\tools\Open-Workbench.ps1 -WithQQ    accepted and explained, but it cannot start anything
#                                         (one H2 owner: see Start-Workbench.ps1)
#
# The work itself lives in tools\Start-Workbench.ps1: this name is kept because the docs,
# the old shortcut and a few habits point at it, and two implementations of "build first,
# then open the browser" would drift apart again.
param([switch]$Check, [switch]$WithQQ, [switch]$NoBrowser)

$ErrorActionPreference = 'Stop'
$start = Join-Path $PSScriptRoot 'Start-Workbench.ps1'
if (-not (Test-Path -LiteralPath $start)) {
    Write-Error "Launcher not found: $start"
    exit 1
}

$forward = @{}
if ($Check) { $forward['Check'] = $true }
if ($WithQQ) { $forward['WithQQ'] = $true }
if ($NoBrowser) { $forward['NoBrowser'] = $true }

& $start @forward
exit $LASTEXITCODE

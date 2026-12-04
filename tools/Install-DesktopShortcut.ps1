# Install-DesktopShortcut.ps1 - create (or repair) the "SPF LifeTwin" desktop shortcut.
#
# The shortcut must be reproducible on another machine, so it is created by a script and
# not by hand: absolute target path, absolute working directory, and a launcher
# (tools\Start-Workbench.ps1) that survives a first run, a broken toolchain and a failed
# build instead of flashing a console window and disappearing.
#
# Deliberately ASCII-only: Windows PowerShell 5.1 reads a BOM-less .ps1 as ANSI.
#
# Usage:
#   .\tools\Install-DesktopShortcut.ps1                 current user's Desktop
#   .\tools\Install-DesktopShortcut.ps1 -AllUsers       C:\Users\Public\Desktop (needs admin)
#   .\tools\Install-DesktopShortcut.ps1 -Uninstall      remove the shortcut again
#   .\tools\Install-DesktopShortcut.ps1 -WhatIf         print what would be written
param(
    [switch]$AllUsers,
    [switch]$Uninstall,
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'

$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$launcher = Join-Path $project 'tools\Start-Workbench.ps1'
$powershellExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
# Ask the shell where the Desktop is instead of assuming %USERPROFILE%\Desktop: on a machine
# with OneDrive folder redirection the real desktop lives somewhere else, and a shortcut in
# the assumed folder is one the user never sees.
$desktop = if ($AllUsers) { Join-Path $env:PUBLIC 'Desktop' } else { [Environment]::GetFolderPath('Desktop') }
if (-not $desktop) { $desktop = Join-Path $env:USERPROFILE 'Desktop' }
$linkPath = Join-Path $desktop 'SPF LifeTwin.lnk'

if (-not (Test-Path -LiteralPath $launcher)) {
    throw "Launcher not found: $launcher"
}
if (-not (Test-Path -LiteralPath $desktop)) {
    New-Item -ItemType Directory -Path $desktop -Force | Out-Null
}

if ($Uninstall) {
    if (Test-Path -LiteralPath $linkPath) {
        if (-not $WhatIf) { Remove-Item -LiteralPath $linkPath -Force }
        Write-Host "removed $linkPath"
    } else {
        Write-Host "nothing to remove: $linkPath"
    }
    exit 0
}

# Icon: prefer one shipped with the repo, then the copy the app already put in the user's
# LOCALAPPDATA, then the default PowerShell icon. No download, no new dependency.
function Find-Icon {
    $candidates = @(
        (Join-Path $project 'workbench\public\lifetwin.ico'),
        (Join-Path $project 'workbench\public\lifetwin-pixel.ico'),
        (Join-Path $project 'docs\lifetwin.ico'),
        (Join-Path $env:LOCALAPPDATA 'SPF-LifeTwin\lifetwin-pixel.ico')
    )
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate)) { return $candidate }
    }
    return $null
}

# A .lnk with a user-profile icon path and no icon would show a blank page; generating the
# missing ico from the shipped PNG keeps the shortcut recognizable. Best effort only.
function New-IconFromPng {
    param([string]$Png, [string]$IcoPath)
    if (-not (Test-Path -LiteralPath $Png)) { return $null }
    try {
        Add-Type -AssemblyName System.Drawing -ErrorAction Stop
        $source = [System.Drawing.Image]::FromFile($Png)
        try {
            $bitmap = New-Object System.Drawing.Bitmap 256, 256
            $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
            try {
                $graphics.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
                $graphics.DrawImage($source, 0, 0, 256, 256)
            } finally { $graphics.Dispose() }
            $handle = $bitmap.GetHicon()
            $icon = [System.Drawing.Icon]::FromHandle($handle)
            [void][IO.Directory]::CreateDirectory((Split-Path -Parent $IcoPath))
            $stream = [IO.File]::Create($IcoPath)
            try { $icon.Save($stream) } finally { $stream.Dispose() }
            return $IcoPath
        } finally { $source.Dispose() }
    } catch {
        Write-Host "icon generation skipped: $($_.Exception.Message)" -ForegroundColor Yellow
        return $null
    }
}

$icon = Find-Icon
if (-not $icon) {
    $png = Join-Path $project 'workbench\public\lifetwin-avatar.png'
    $icon = New-IconFromPng -Png $png -IcoPath (Join-Path $env:LOCALAPPDATA 'SPF-LifeTwin\lifetwin-pixel.ico')
}

# -NoProfile keeps a broken profile out of the way; -ExecutionPolicy Bypass is deliberate:
# a repository that arrived as a zip carries Mark-of-the-Web on every file, and RemoteSigned
# would refuse to run the launcher at all (a silent, unexplainable dead end).
$arguments = '-NoProfile -ExecutionPolicy Bypass -File "{0}"' -f $launcher
$workingDirectory = $project
$description = 'Open the SPF LifeTwin workbench'

if ($WhatIf) {
    Write-Host "would write : $linkPath"
    Write-Host "target      : $powershellExe"
    Write-Host "arguments   : $arguments"
    Write-Host "workdir     : $workingDirectory"
    Write-Host "icon        : $(if ($icon) { $icon } else { '(default)' })"
    exit 0
}

$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut($linkPath)
$shortcut.TargetPath = $powershellExe
$shortcut.Arguments = $arguments
$shortcut.WorkingDirectory = $workingDirectory
$shortcut.Description = $description
# 1 = normal window: the first run compiles in this console and a failure must stay visible.
$shortcut.WindowStyle = 1
if ($icon) { $shortcut.IconLocation = "$icon,0" }
$shortcut.Save()

Write-Host "shortcut written: $linkPath" -ForegroundColor Green
$check = $shell.CreateShortcut($linkPath)
[pscustomobject]@{
    Path = $linkPath
    Target = $check.TargetPath
    Arguments = $check.Arguments
    WorkingDirectory = $check.WorkingDirectory
    Icon = $check.IconLocation
    WindowStyle = $check.WindowStyle
} | Format-List

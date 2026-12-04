$ErrorActionPreference='Stop'
[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
$names=@('WINWORD','EXCEL','POWERPNT')
$trusted = @($env:ProgramFiles, ${env:ProgramFiles(x86)}) | Where-Object { $_ } | ForEach-Object {
    $base = Join-Path $_ 'Microsoft Office\root\Office16'
    foreach ($name in $names) { Join-Path $base ($name+'.exe') }
}
function Get-OfficeWindows {
    Get-Process -Name $names -ErrorAction SilentlyContinue | Where-Object {
        $_.MainWindowHandle -ne 0 -and $_.SessionId -eq [Diagnostics.Process]::GetCurrentProcess().SessionId -and
            $trusted -contains $_.Path
    }
}
if ($env:TWIN_WINDOW_ACTION -eq 'list') {
    $windows = @(Get-OfficeWindows | Select-Object -First 100 Id,ProcessName,MainWindowTitle)
    ConvertTo-Json -InputObject $windows -Compress
    exit 0
}
$window = Get-OfficeWindows | Where-Object Id -eq ([int]$env:TWIN_WINDOW_PID) | Select-Object -First 1
if (!$window) { throw 'Window is outside the Office allowlist' }
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class OfficeWindow {
 [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr h, int action);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
}
"@
$handle=$window.MainWindowHandle
switch ($env:TWIN_WINDOW_ACTION) {
 'minimize' { if (![OfficeWindow]::ShowWindowAsync($handle,6)) { throw 'Minimize failed' } }
 'restore' { if (![OfficeWindow]::ShowWindowAsync($handle,9)) { throw 'Restore failed' } }
 'focus' { $null=[OfficeWindow]::ShowWindowAsync($handle,9); if (![OfficeWindow]::SetForegroundWindow($handle)) { throw 'Windows refused foreground activation' } }
 default { throw 'Invalid operation' }
}
Write-Output $env:TWIN_WINDOW_ACTION

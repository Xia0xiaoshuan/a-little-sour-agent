# Start-Workbench.ps1 - the desktop-shortcut entry point for SPF LifeTwin.
#
# Why this file exists: the shortcut used to point straight at Open-Workbench.ps1, which
# ran the real launch inside a hidden child process, only waited 55 seconds for it and
# threw the console away on failure. A first run (which has to compile first), a missing
# JDK, or a broken build therefore all looked like "double-click does nothing".
# This launcher does the slow work in the visible console, checks the toolchain before it
# starts anything, opens the exact URL the JVM printed, and turns every failure into a
# message box plus a log file the user can find.
#
# Deliberately ASCII-only: Windows PowerShell 5.1 reads a BOM-less .ps1 as ANSI and this
# repository has already been bitten once by a Chinese comment breaking the parser. The
# Chinese explanation lives in the usage guide (the .md file next to this directory).
#
# Usage:
#   .\tools\Start-Workbench.ps1              open the workbench (starts it when needed)
#   .\tools\Start-Workbench.ps1 -Check       run the product self-check first, then open it
#   .\tools\Start-Workbench.ps1 -NoBrowser   start it and print the URL only
#   .\tools\Start-Workbench.ps1 -WithQQ      accepted but cannot work (see the note it prints)
#   .\tools\Start-Workbench.ps1 -NoBuild     never build anything (another process is building)
#   .\tools\Start-Workbench.ps1 -NoPause     never wait for Enter before closing on failure
param(
    [switch]$Check,
    [switch]$NoBrowser,
    [switch]$WithQQ,
    [switch]$NoBuild,
    [switch]$NoPause
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$dataDir = if ($env:LIFETWIN_DATA) { [IO.Path]::GetFullPath($env:LIFETWIN_DATA) } else { Join-Path $project '.lifetwin' }
try { [void][IO.Directory]::CreateDirectory($dataDir) } catch { $dataDir = $env:TEMP }

$launcherLog = Join-Path $dataDir 'launcher.log'
$childOutLog = Join-Path $dataDir 'launcher-output.log'
$childErrLog = Join-Path $dataDir 'launcher-error.log'
$buildLog = Join-Path $dataDir 'launcher-build.log'
$powershellExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'

try { $Host.UI.RawUI.WindowTitle = 'SPF LifeTwin' } catch { }

function Write-Log {
    param([string]$Message, [string]$Level = 'INFO')
    $line = '{0} [{1}] {2}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Level, $Message
    try { Add-Content -LiteralPath $launcherLog -Value $line -Encoding UTF8 -ErrorAction SilentlyContinue } catch { }
    switch ($Level) {
        'ERROR' { Write-Host $Message -ForegroundColor Red }
        'WARN' { Write-Host $Message -ForegroundColor Yellow }
        'OK' { Write-Host $Message -ForegroundColor Green }
        default { Write-Host $Message }
    }
}

# Read a file another process may be writing to. Get-Content fails with "in use" as soon
# as the child JVM holds the handle, which is exactly when the tail is worth reading.
function Read-LogText {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return '' }
    try {
        $stream = [IO.File]::Open($Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
        try { return (New-Object IO.StreamReader($stream)).ReadToEnd() } finally { $stream.Dispose() }
    } catch { return '' }
}

function Get-Tail {
    param([string]$Text, [int]$Lines = 20)
    if (-not $Text) { return @() }
    $all = $Text -split "`r?`n"
    if ($all.Count -le $Lines) { return $all }
    return $all[($all.Count - $Lines)..($all.Count - 1)]
}

function Show-Failure {
    param([string]$Message, [string[]]$LogFiles = @())
    Write-Log $Message 'ERROR'
    $shown = @()
    foreach ($file in $LogFiles) {
        if (-not $file -or -not (Test-Path -LiteralPath $file)) { continue }
        $tail = Get-Tail (Read-LogText $file) 20
        if (-not $tail.Count) { continue }
        Write-Host ''
        Write-Host "--- last lines of $file ---" -ForegroundColor DarkGray
        foreach ($line in $tail) { Write-Host "  $line" -ForegroundColor DarkGray }
        $shown += $file
    }
    $box = $Message
    $box += "`n`nLauncher log:`n$launcherLog"
    if ($shown.Count) { $box += "`n`nOther logs:" + ($shown | ForEach-Object { "`n$_" } | Out-String).TrimEnd() }
    try {
        Add-Type -AssemblyName System.Windows.Forms -ErrorAction Stop
        [void][Windows.Forms.MessageBox]::Show($box, 'SPF LifeTwin', 'OK', 'Error')
    } catch { }
    if (-not $NoPause -and $Host.Name -eq 'ConsoleHost') {
        Write-Host ''
        try { [void](Read-Host 'Press Enter to close this window') } catch { }
    }
    exit 1
}

function Get-ProcessText {
    return ((Read-LogText $childOutLog) + "`n" + (Read-LogText $childErrLog))
}

function ConvertTo-ComparablePath {
    param([string]$Path)
    if (-not $Path) { return '' }
    try { return ([IO.Path]::GetFullPath($Path)).TrimEnd('\').ToLowerInvariant() } catch { return $Path.TrimEnd('\').ToLowerInvariant() }
}

# The workbench serves one project and answers /api/project with its real path; matching
# that answer is how we tell "our" instance from any other listener on the machine.
function Test-WorkbenchUrl {
    param([string]$Url)
    try {
        $state = Invoke-RestMethod -Uri ($Url + 'api/project') -TimeoutSec 3
        if ($state -and $state.project) {
            return ((ConvertTo-ComparablePath ([string]$state.project)) -eq (ConvertTo-ComparablePath $project))
        }
    } catch { }
    return $false
}

function Get-WorkbenchUrl {
    # 1) the exact URL the JVM printed on its first line (port 0 = kernel picks the port)
    $printed = @()
    foreach ($match in [regex]::Matches((Read-LogText $childOutLog), 'http://127\.0\.0\.1:\d+/')) { $printed += $match.Value }
    foreach ($url in ($printed | Select-Object -Last 3)) { if (Test-WorkbenchUrl $url) { return $url } }
    # 2) any java.exe already serving this project (started by someone else, e.g. a console)
    $apps = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue
    foreach ($app in $apps) {
        if (-not $app.CommandLine -or $app.CommandLine -notmatch 'life\.spf\.LifeTwin') { continue }
        $listeners = Get-NetTCPConnection -State Listen -OwningProcess $app.ProcessId -ErrorAction SilentlyContinue
        foreach ($listener in $listeners) {
            if ($listener.LocalAddress -ne '127.0.0.1' -or $listener.LocalPort -eq 5701) { continue }
            $url = "http://127.0.0.1:$($listener.LocalPort)/"
            if (Test-WorkbenchUrl $url) { return $url }
        }
    }
    return $null
}

function Open-WorkbenchUrl {
    param([string]$Url)
    Write-Log "Workbench is ready: $Url" 'OK'
    if ($NoBrowser) {
        Write-Host $Url
        return
    }
    try { Start-Process $Url } catch { Show-Failure "The workbench is running at $Url but no browser could be opened for it." }
    Write-Log "Logs: $launcherLog"
}

# A running instance older than the local build serves stale classes: the user double-clicks,
# lands on the old UI, and sees none of the recent changes. Comparing the JVM's start time
# with the compiled entry class is the cheapest way to know, and saying it out loud is the
# whole point - silently opening an old page is the failure mode this guards against.
function Get-StaleProcess {
    $built = Join-Path $project 'target/classes/life/spf/LifeTwin.class'
    if (-not (Test-Path -LiteralPath $built)) { return $null }
    $builtAt = (Get-Item -LiteralPath $built).LastWriteTime
    $apps = @()
    try { $apps = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue } catch { return $null }
    foreach ($app in $apps) {
        if (-not $app.CommandLine -or $app.CommandLine -notmatch 'life\.spf\.LifeTwin') { continue }
        # Windows PowerShell 5.1 already hands back a DateTime; only convert a CIM string.
        $started = $null
        try {
            if ($app.CreationDate -is [datetime]) { $started = $app.CreationDate }
            elseif ($app.CreationDate) { $started = [Management.ManagementDateTimeConverter]::ToDateTime($app.CreationDate) }
        } catch { continue }
        if ($started -and $started -lt $builtAt) {
            return [pscustomobject]@{ ProcessId = $app.ProcessId; Started = $started; BuiltAt = $builtAt }
        }
    }
    return $null
}

function Show-StaleReminder {
    param($Stale)
    $message = @"
The running SPF LifeTwin was started at $($Stale.Started.ToString('yyyy-MM-dd HH:mm:ss')), but the code
was built at $($Stale.BuiltAt.ToString('yyyy-MM-dd HH:mm:ss')).

You are looking at the OLD build, so the newest changes are not visible.

To pick up the new build: close it first (Task Manager -> Details -> end java.exe), then
start the shortcut again.
"@
    Write-Log $message 'WARN'
    try {
        Add-Type -AssemblyName System.Windows.Forms -ErrorAction Stop
        [void][Windows.Forms.MessageBox]::Show($message, 'SPF LifeTwin', 'OK', 'Warning')
    } catch { }
}

# --- toolchain -------------------------------------------------------------------

function Get-JavaMajor {
    param([string]$JavaExe)
    if (-not $JavaExe -or -not (Test-Path -LiteralPath $JavaExe)) { return 0 }
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $raw = (& $JavaExe '-version' 2>&1 | Out-String) } catch { $raw = '' } finally { $ErrorActionPreference = $previous }
    if ($raw -match 'version "(\d+)(?:\.(\d+))?') {
        $major = [int]$Matches[1]
        if ($major -eq 1 -and $Matches[2]) { $major = [int]$Matches[2] }
        return $major
    }
    return 0
}

# The kernel is compiled with <maven.compiler.release>21</maven.compiler.release>, so a JDK
# below 21 fails with a wall of text about release 21. Look for a usable JDK up front and
# say what was found instead.
function Find-Jdk {
    $candidates = New-Object System.Collections.ArrayList
    if ($env:LIFETWIN_JAVA_HOME) { [void]$candidates.Add($env:LIFETWIN_JAVA_HOME) }
    foreach ($root in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Microsoft', 'C:\Program Files\Zulu', 'C:\Program Files\Amazon Corretto')) {
        if (-not (Test-Path -LiteralPath $root)) { continue }
        Get-ChildItem -LiteralPath $root -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { [void]$candidates.Add($_.FullName) }
    }
    if ($env:JAVA_HOME) { [void]$candidates.Add($env:JAVA_HOME) }
    $onPath = Get-Command 'java.exe' -ErrorAction SilentlyContinue
    if ($onPath) { [void]$candidates.Add((Split-Path (Split-Path $onPath.Source))) }

    $best = $null
    $bestMajor = 0
    $seen = New-Object System.Collections.ArrayList
    # 'home' is a ReadOnly + AllScope PowerShell variable: naming a loop variable after it
    # throws "Cannot overwrite variable HOME" on the first iteration.
    foreach ($candidateHome in $candidates) {
        if (-not $candidateHome) { continue }
        $major = Get-JavaMajor (Join-Path $candidateHome 'bin/java.exe')
        if (-not $major) { continue }
        [void]$seen.Add("$candidateHome (Java $major)")
        if ($major -ge 21 -and $major -gt $bestMajor) { $best = $candidateHome; $bestMajor = $major }
    }
    return [pscustomobject]@{ Home = $best; Major = $bestMajor; Seen = ($seen | Select-Object -Unique) }
}

function Find-Maven {
    if ($env:LIFETWIN_MAVEN -and (Test-Path -LiteralPath $env:LIFETWIN_MAVEN)) { return $env:LIFETWIN_MAVEN }
    foreach ($name in @('mvn.cmd', 'mvn.exe')) {
        $found = Get-Command $name -ErrorAction SilentlyContinue
        if ($found) { return $found.Source }
    }
    foreach ($var in @('MAVEN_HOME', 'M2_HOME')) {
        # Not 'home': that name is read-only in PowerShell (see Find-Jdk).
        $mavenHome = [Environment]::GetEnvironmentVariable($var)
        if (-not $mavenHome) { continue }
        foreach ($leaf in @('bin/mvn.cmd', 'bin/mvn.exe', 'mvn.cmd')) {
            $candidate = Join-Path $mavenHome $leaf
            if (Test-Path -LiteralPath $candidate) { return $candidate }
        }
    }
    return $null
}

# Install-BundledPlugins.ps1 calls a bare mvn.cmd, so a Maven found through MAVEN_HOME has
# to be on PATH as well.
function Add-ToPath {
    param([string]$Directory)
    if (-not $Directory) { return }
    $current = ($env:PATH -split ';') | Where-Object { $_ }
    if ($current -notcontains $Directory) { $env:PATH = $Directory.TrimEnd('\') + ';' + $env:PATH }
}

# Run a native command in the visible console and also keep its output in a log file.
function Invoke-Visible {
    param([string]$Exe, [string[]]$Arguments, [string]$WorkingDirectory, [string]$LogFile, [hashtable]$Environment)
    $saved = @{}
    foreach ($key in $Environment.Keys) {
        $saved[$key] = [Environment]::GetEnvironmentVariable($key)
        [Environment]::SetEnvironmentVariable($key, [string]$Environment[$key])
    }
    $previous = $ErrorActionPreference
    # Native tools write progress to stderr; merging stderr into a pipeline with
    # ErrorActionPreference=Stop turns that into a terminating NativeCommandError.
    $ErrorActionPreference = 'Continue'
    Push-Location $WorkingDirectory
    try {
        & $Exe @Arguments 2>&1 | Tee-Object -FilePath $LogFile -Append
        $code = $LASTEXITCODE
    } catch {
        Write-Log ("Command failed: " + $_.Exception.Message) 'ERROR'
        $code = 1
    } finally {
        Pop-Location
        $ErrorActionPreference = $previous
        foreach ($key in $saved.Keys) {
            if ($null -eq $saved[$key]) { Remove-Item -LiteralPath "Env:$key" -ErrorAction SilentlyContinue }
            else { [Environment]::SetEnvironmentVariable($key, $saved[$key]) }
        }
    }
    return $code
}

# --- launch ----------------------------------------------------------------------

function Start-WorkbenchChild {
    param([string]$Mode, [string]$OutLog = $childOutLog, [string]$ErrLog = $childErrLog)
    $arguments = '-NoProfile -ExecutionPolicy Bypass -File "{0}" {1}' -f (Join-Path $project 'lifetwin.ps1'), $Mode
    return Start-Process -FilePath $powershellExe -ArgumentList $arguments -WorkingDirectory $project `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $OutLog -RedirectStandardError $ErrLog
}

function Wait-WorkbenchUrl {
    param($Child, [int]$TimeoutSeconds = 180)
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $url = Get-WorkbenchUrl
        if ($url) { return [pscustomobject]@{ Url = $url; Exited = $false } }
        if ($Child -and $Child.HasExited) {
            Start-Sleep -Milliseconds 400
            $url = Get-WorkbenchUrl
            return [pscustomobject]@{ Url = $url; Exited = $true }
        }
    }
    return [pscustomobject]@{ Url = $null; Exited = $false }
}

# --- main ------------------------------------------------------------------------

$mutex = $null
$locked = $false
try {
    $mutex = New-Object Threading.Mutex($false, 'Local\SPFLifeTwinWorkbenchLauncher')
    try { $locked = $mutex.WaitOne(120000) } catch [Threading.AbandonedMutexException] { $locked = $true }
} catch { }

try {
    Write-Log "Launcher start (project $project, pid $PID)"

    # -WithQQ is accepted so an old shortcut or habit does not fail on an unknown parameter,
    # but it deliberately starts nothing: a QQ listener is a second process that would need
    # the same H2 store, and the store is opened without AUTO_SERVER (one owner only), so
    # that process can only die. Saying so beats a flag that pretends to work.
    if ($WithQQ) {
        Write-Log @"
-WithQQ cannot start the QQ listener: the workbench holds the local database (H2 gives it to
one process, and it is not opened with AUTO_SERVER), and the workbench process itself has no
QQ listen loop. Nothing was started for it.
To receive QQ messages: close the workbench (Task Manager: end java.exe), then run
  .\lifetwin.ps1 qq listen . 5701
"@ 'WARN'
    }

    if ($Check) {
        $checkScript = Join-Path $PSScriptRoot 'Check-Product.ps1'
        if (Test-Path -LiteralPath $checkScript) {
            Write-Log 'Running the product self-check first (about a minute)...'
            $code = Invoke-Visible -Exe $powershellExe -Arguments @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $checkScript, '-SkipLiveUi') `
                -WorkingDirectory $project -LogFile $buildLog -Environment @{}
            if ($code -ne 0) {
                try {
                    Add-Type -AssemblyName System.Windows.Forms -ErrorAction Stop
                    $answer = [Windows.Forms.MessageBox]::Show(
                        "The self-check found a problem (the console window has the details).`n`nOpen the workbench anyway?",
                        'SPF LifeTwin', 'YesNo', 'Warning')
                    if ($answer -ne 'Yes') { exit 1 }
                } catch { }
            }
        }
    }

    # An instance that is already up needs no build and no second JVM: just show it. If that
    # instance is older than the build, say so before opening the browser (see Get-StaleProcess).
    $url = Get-WorkbenchUrl
    if ($url) {
        $stale = Get-StaleProcess
        if ($stale) { Show-StaleReminder $stale }
        Write-Log 'SPF LifeTwin is already running; opening the browser instead of starting a second instance.'
        Open-WorkbenchUrl $url
        exit 0
    }

    if (-not $locked) {
        Show-Failure 'Another LifeTwin launch is still in progress (or a previous one is stuck). Wait for it to finish, then try again.'
    }

    $jdk = Find-Jdk
    if (-not $jdk.Home) {
        $seen = if ($jdk.Seen.Count) { 'Found: ' + ($jdk.Seen -join '; ') } else { 'No java.exe was found at all.' }
        Show-Failure @"
SPF LifeTwin needs a JDK 21 or newer to run, and none was found.
$seen

Fix: install a JDK 21+ (for example Eclipse Temurin 21) and either put it on PATH or point
LIFETWIN_JAVA_HOME at it, for example:
  setx LIFETWIN_JAVA_HOME "C:\Program Files\Java\jdk-21"
Then start the shortcut again.
"@
    }
    Write-Log "JDK: $($jdk.Home) (Java $($jdk.Major))"
    # Hand the verified JDK to lifetwin.ps1 so it does not have to guess from JAVA_HOME.
    $env:LIFETWIN_JAVA_HOME = $jdk.Home

    $mvn = Find-Maven
    if (-not $mvn) {
        Show-Failure @"
Maven was not found, so the project cannot be compiled.
Fix: install Maven and put mvn.cmd on PATH (or point MAVEN_HOME / LIFETWIN_MAVEN at it),
then start the shortcut again.
"@
    }
    Add-ToPath (Split-Path $mvn)
    Write-Log "Maven: $mvn"

    # 1) kernel: classpath.txt and the compiled entry class must both exist, otherwise the
    #    JVM would fail with NoClassDefFoundError a second after the window opened.
    $built = $false
    $needsCore = -not (Test-Path -LiteralPath (Join-Path $project 'target/classpath.txt')) -or
        -not (Test-Path -LiteralPath (Join-Path $project 'target/classes/life/spf/LifeTwin.class'))
    if ($needsCore) {
        if ($NoBuild) {
            Write-Log 'The kernel is not built, and -NoBuild was given: starting anyway.' 'WARN'
        } else {
        Write-Log 'First run: compiling the kernel. This happens once and takes a minute or two...' 
        $buildArgs = @('-B', 'install', '-DskipTests', 'dependency:build-classpath', '-Dmdep.outputFile=target/classpath.txt')
        $code = Invoke-Visible -Exe $mvn -Arguments $buildArgs -WorkingDirectory $project -LogFile $buildLog `
            -Environment @{ JAVA_HOME = $jdk.Home }
        if ($code -ne 0) {
            Show-Failure @"
Compiling the kernel failed (mvn exit $code).

Run this in a console to see the full output:
  cd $project
  mvn -B install -DskipTests dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
"@ @($buildLog)
        }
        if (-not (Test-Path -LiteralPath (Join-Path $project 'target/classpath.txt'))) {
            Show-Failure 'The build finished but target/classpath.txt is still missing, so the launcher cannot compute the runtime classpath.' @($buildLog)
        }
        $built = $true
        Write-Log 'Kernel build finished.' 'OK'
        }
    }

    # 2) bundled plugins. The ready marker alone is not enough: a cleaned extensions/lib
    #    leaves a marker that lies, and a rebuilt plugin leaves an older jar behind
    #    (extensions/lib is deliberately not in git, so only the copy counts).
    $pluginNames = @('lifecore-coursework', 'lifecore-qq')
    $pluginsDirty = $false
    foreach ($name in $pluginNames) {
        $copy = Join-Path $project "extensions/lib/$name.jar"
        $builtJar = Get-ChildItem -Path (Join-Path $project "plugins/$name/target/$name-*.jar") -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notmatch 'sources|javadoc|original-' } |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not (Test-Path -LiteralPath $copy)) {
            Write-Log "extensions/lib/$name.jar is missing." 'WARN'
            $pluginsDirty = $true
        } elseif ($builtJar -and $builtJar.LastWriteTime -gt (Get-Item -LiteralPath $copy).LastWriteTime) {
            Write-Log "extensions/lib/$name.jar is older than the jar build ($($builtJar.Name))." 'WARN'
            $pluginsDirty = $true
        }
    }
    $pluginsReady = (Test-Path -LiteralPath (Join-Path $project 'target/bundled-plugins.ready')) -and -not $pluginsDirty
    if (-not $pluginsReady -and $NoBuild) {
        Write-Log 'The bundled plugins look out of date, and -NoBuild was given: starting anyway.' 'WARN'
    } elseif (-not $pluginsReady) {
        Write-Log 'Installing the bundled plugins into extensions/lib...'
        $install = Join-Path $PSScriptRoot 'Install-BundledPlugins.ps1'
        if (-not (Test-Path -LiteralPath $install)) { Show-Failure "tools\Install-BundledPlugins.ps1 is missing, so the bundled plugins cannot be installed." }
        $installArgs = @{ Jdk = $jdk.Home }
        if ($built) { $installArgs['CoreInstalled'] = $true }
        $env:JAVA_HOME = $jdk.Home
        try { & $install @installArgs } catch {
            Show-Failure ("Installing the bundled plugins failed: " + $_.Exception.Message) @($buildLog)
        }
        foreach ($name in $pluginNames) {
            if (-not (Test-Path -LiteralPath (Join-Path $project "extensions/lib/$name.jar"))) {
                Show-Failure "The plugin install finished but extensions/lib/$name.jar is still missing." @($buildLog)
            }
        }
        Write-Log 'Bundled plugins installed.' 'OK'
    }

    # 3) frontend: the kernel resolves workbench/dist when the workbench starts, so a fresh
    #    clone without a build dies before it can print a URL.
    if (-not (Test-Path -LiteralPath (Join-Path $project 'workbench/dist/index.html'))) {
        if ($NoBuild) {
            Write-Log 'The frontend is not built, and -NoBuild was given: starting anyway.' 'WARN'
        } else {
        $npm = Get-Command 'npm.cmd' -ErrorAction SilentlyContinue
        if (-not $npm) { $npm = Get-Command 'npm.exe' -ErrorAction SilentlyContinue }
        if (-not $npm) { $npm = Get-Command 'npm' -ErrorAction SilentlyContinue }
        if (-not $npm) {
            Show-Failure @"
The frontend is not built (workbench/dist/index.html is missing) and npm was not found.
Fix: install Node.js 20+, then run:
  cd $project\workbench
  npm install
  npm run build
"@
        }
        Write-Log 'The frontend is not built yet; building workbench/dist (once, takes a minute)...'
        $workbenchDir = Join-Path $project 'workbench'
        if (-not (Test-Path -LiteralPath (Join-Path $workbenchDir 'node_modules'))) {
            $code = Invoke-Visible -Exe $npm.Source -Arguments @('install') -WorkingDirectory $workbenchDir -LogFile $buildLog -Environment @{}
            if ($code -ne 0) { Show-Failure "npm install failed (exit $code) in workbench\." @($buildLog) }
        }
        $code = Invoke-Visible -Exe $npm.Source -Arguments @('run', 'build') -WorkingDirectory $workbenchDir -LogFile $buildLog -Environment @{}
        if ($code -ne 0) { Show-Failure "Building the frontend failed (npm run build exit $code)." @($buildLog) }
        if (-not (Test-Path -LiteralPath (Join-Path $project 'workbench/dist/index.html'))) {
            Show-Failure 'npm run build reported success but workbench/dist/index.html is still missing.' @($buildLog)
        }
        Write-Log 'Frontend build finished.' 'OK'
        }
    }

    # 4) start the workbench. This is the only mode that serves the UI: in the current plugin
    #    split the QQ listener only listens (see plugins\lifecore-qq ...\QQCommand.java) and
    #    cannot run beside the workbench on the same store, so the shortcut starts exactly one
    #    process. -WithQQ explains that instead of starting something that must fail.
    Write-Log 'Starting: lifetwin.ps1 workbench .'
    try { $child = Start-WorkbenchChild 'workbench .' } catch {
        Show-Failure ("The launcher could not start java: " + $_.Exception.Message)
    }
    $result = Wait-WorkbenchUrl -Child $child -TimeoutSeconds 180
    if (-not $result.Url) {
        $text = Get-ProcessText
        if ($text -match 'already running|already in use|Database may be already in use') {
            Write-Log 'The local database is in use by another LifeTwin process.' 'WARN'
            Start-Sleep -Seconds 2
            $url = Get-WorkbenchUrl
            if ($url) {
                $result = [pscustomobject]@{ Url = $url; Exited = $true }
            } else {
                Show-Failure @"
SPF LifeTwin is already running, but it is not answering as the workbench for
$project (another command may be using the database).

Close it first (Task Manager: end java.exe) and start the shortcut again.
"@ @($childOutLog, $childErrLog)
            }
        } elseif ($result.Exited) {
            Show-Failure @"
The workbench exited before it became ready. The last lines of its log are above.
"@ @($childErrLog, $childOutLog)
        } else {
            Show-Failure @"
The workbench did not answer within 3 minutes. It may still be starting; check the logs
below, then try the shortcut again.
"@ @($childErrLog, $childOutLog)
        }
    }
    Open-WorkbenchUrl $result.Url
    exit 0
} catch {
    Show-Failure ("Unexpected launcher error: " + $_.Exception.Message) @($childErrLog, $childOutLog)
} finally {
    if ($mutex) {
        if ($locked) { try { $mutex.ReleaseMutex() } catch { } }
        try { $mutex.Dispose() } catch { }
    }
}

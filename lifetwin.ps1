# Run from any directory. Arguments after the command are passed directly to Java.
$ErrorActionPreference = 'Stop'
$twinArgs = $args
$priorKey = $env:DEEPSEEK_API_KEY
Push-Location $PSScriptRoot
try {
    # Java 21 is the compile target, so an old JAVA_HOME is not 'good enough': pick a JDK
    # that can actually run the classes, and say so plainly when there is none. Reading
    # the 'release' file avoids spawning java.exe for every candidate.
    # NOTE: the parameter must not be called 'home': HOME is a ReadOnly+AllScope PowerShell
    # variable, so binding a parameter of that name throws "Cannot overwrite variable HOME"
    # before the function body ever runs.
    function Get-JavaMajor([string]$jdkHome) {
        $release = Join-Path $jdkHome 'release'
        if (Test-Path $release) {
            $hit = Select-String -Path $release -Pattern '^JAVA_VERSION="(\d+)(?:\.(\d+))?"' -ErrorAction SilentlyContinue |
                Select-Object -First 1
            if ($hit) {
                $major = [int]$hit.Matches[0].Groups[1].Value
                if ($major -eq 1 -and $hit.Matches[0].Groups[2].Value) { $major = [int]$hit.Matches[0].Groups[2].Value }
                return $major
            }
        }
        if ($jdkHome -match 'jdk-?(\d+)') { return [int]$Matches[1] }
        return 0
    }
    $jdk = $env:LIFETWIN_JAVA_HOME
    if ($jdk -and !(Test-Path (Join-Path $jdk 'bin/java.exe'))) { $jdk = $null }
    if (!$jdk) {
        $candidates = @()
        foreach ($root in @('C:/Program Files/Java', 'C:/Program Files/Eclipse Adoptium', 'C:/Program Files/Microsoft')) {
            if (Test-Path $root) {
                $candidates += Get-ChildItem $root -Directory -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
            }
        }
        if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
        $best = $null
        $bestMajor = 0
        foreach ($candidate in $candidates) {
            if (!(Test-Path (Join-Path $candidate 'bin/java.exe'))) { continue }
            $major = Get-JavaMajor $candidate
            if ($major -ge 21 -and $major -gt $bestMajor) { $best = $candidate; $bestMajor = $major }
        }
        $jdk = $best
    }
    if (!$jdk) {
        $host.UI.WriteErrorLine(@"
Java 21 or newer is required and none was found.
Install a JDK 21+ (for example Eclipse Temurin 21), then either put it on PATH or point
LIFETWIN_JAVA_HOME at it, for example:
  setx LIFETWIN_JAVA_HOME "C:\Program Files\Java\jdk-21"
"@)
        exit 1
    }
    $major = Get-JavaMajor $jdk
    if ($major -gt 0 -and $major -lt 21) {
        $host.UI.WriteErrorLine("$jdk is Java $major, but LifeTwin needs Java 21 or newer. Point LIFETWIN_JAVA_HOME at a JDK 21+ and start again.")
        exit 1
    }
    $java = Join-Path $jdk 'bin/java.exe'
    # First run after a fresh clone: compile here instead of failing with an instruction nobody reads.
    # 'mvn install' alone does NOT write target/classpath.txt, so both goals are required.
    if (!(Test-Path target/classpath.txt) -or !(Test-Path target/classes/life/spf/LifeTwin.class)) {
        $buildCommand = 'install -DskipTests dependency:build-classpath -Dmdep.outputFile=target/classpath.txt'
        $mvn = $null
        $found = Get-Command mvn.cmd -ErrorAction SilentlyContinue
        if ($found) { $mvn = $found.Source }
        if (!$mvn -and $env:MAVEN_HOME) { $mvn = Join-Path $env:MAVEN_HOME 'bin/mvn.cmd' }
        if (!$mvn -and $env:M2_HOME) { $mvn = Join-Path $env:M2_HOME 'bin/mvn.cmd' }
        if (!$mvn) {
            # Plain text on stderr, then exit: a throw would bury this in PowerShell error decoration.
            $host.UI.WriteErrorLine(@"
Maven was not found, so the project cannot be compiled. Install Maven and put mvn on PATH, then run:
  mvn -B install -DskipTests dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
Or point MAVEN_HOME at your Maven install and start this script again.
"@)
            exit 1
        }
        Write-Host 'First run: compiling the project. This happens once and takes a minute or two...' -ForegroundColor Cyan
        $env:JAVA_HOME = $jdk
        & $mvn -B -q $buildCommand.Split(' ')
        if ($LASTEXITCODE -ne 0) {
            $host.UI.WriteErrorLine("Compilation failed (mvn exit $LASTEXITCODE). Run this and read the first error:`n  mvn -B $buildCommand")
            exit 1
        }
        if (!(Test-Path target/classpath.txt)) {
            $host.UI.WriteErrorLine('Compilation finished but target/classpath.txt is missing.')
            exit 1
        }
        Write-Host 'Build finished.' -ForegroundColor Cyan
    }
    if (!(Test-Path target/bundled-plugins.ready)) {
        & "$PSScriptRoot/tools/Install-BundledPlugins.ps1" -Jdk $jdk
    }
    $workbenchModel = ($twinArgs[0] -eq 'workbench' -or $twinArgs -contains '--workbench') -and (Test-Path (Join-Path $env:LOCALAPPDATA 'SPF-LifeTwin/deepseek.dpapi'))
    if (($workbenchModel -or $twinArgs[0] -in @('reflect-cloud','ask-cloud','chat-cloud','team-cloud','agent','agent-chat') -or ($twinArgs[0] -eq 'desktop' -and $twinArgs[1] -eq 'do-cloud')) -and !$priorKey) {
        $cipher = Get-Content -Raw (Join-Path $env:LOCALAPPDATA 'SPF-LifeTwin/deepseek.dpapi')
        $secure = ConvertTo-SecureString $cipher.Trim()
        $env:DEEPSEEK_API_KEY = [Net.NetworkCredential]::new('', $secure).Password
    }
    # QQ commands need the OneBot token; load it from NapCat's config so the desktop shortcut just works.
    # The file name contains the QQ account, so glob it instead of hardcoding: works for any account.
    if ($twinArgs[0] -eq 'qq') {
        if (!$env:LIFETWIN_QQ_TOKEN) {
            $napcatDir = Join-Path $env:LOCALAPPDATA 'SPF-LifeTwin/NapCat-4.18.42/config'
            $napcat = Get-ChildItem -Path (Join-Path $napcatDir 'onebot11_*.json') -ErrorAction SilentlyContinue |
                Select-Object -First 1
            if ($napcat) {
                $cfg = Get-Content -Raw $napcat.FullName | ConvertFrom-Json
                $env:LIFETWIN_QQ_TOKEN = $cfg.network.httpServers[0].token
            }
        }
        if (!$env:LIFETWIN_QQ_API_PORT) { $env:LIFETWIN_QQ_API_PORT = '3000' }
    }
    # The coursework reader and sandbox need a real Python; hermes' python lacks the deps.
    if (!$env:LIFETWIN_COURSEWORK_PYTHON -and (Test-Path 'C:/Python314/python.exe')) {
        $env:LIFETWIN_COURSEWORK_PYTHON = 'C:/Python314/python.exe'
    }
    if (!$env:LIFETWIN_SANDBOX_PYTHON -and (Test-Path 'C:/Python314/python.exe')) {
        $env:LIFETWIN_SANDBOX_PYTHON = 'C:/Python314/python.exe'
    }
    # Preflight: if a listener already owns the port, don't launch a second JVM (it would crash on the
    # locked H2 database with an ugly stack trace). Show a clear message and exit cleanly instead.
    if ($twinArgs[0] -eq 'qq' -and $twinArgs[1] -eq 'listen') {
        $port = if ($twinArgs[3] -match '^\d+$') { [int]$twinArgs[3] } else { 5701 }
        if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
            Write-Host ''
            Write-Host "SPF LifeTwin is already running (port $port in use)." -ForegroundColor Yellow
            Write-Host 'Do not start it twice. To restart: end java.exe in Task Manager, then launch again.' -ForegroundColor Yellow
            Write-Host ''
            exit 0
        }
    }
    # Preflight for every command that opens the local database. H2 locks the file exclusively, so a
    # second launch dies with a stack trace that says nothing useful to a user. Checking the lock and
    # explaining the situation is friendlier and cheaper than the crash.
    if ($twinArgs.Count -gt 0 -and $twinArgs[0] -notin @('help', '--help', '-h')) {
        $dataDir = if ($env:LIFETWIN_DATA) { $env:LIFETWIN_DATA } else { '.lifetwin' }
        $dbFile = Join-Path $dataDir 'memory.mv.db'
        if (Test-Path $dbFile) {
            $locked = $false
            try {
                $probe = [System.IO.File]::Open($dbFile, 'Open', 'ReadWrite', 'None')
                $probe.Close()
            } catch {
                $locked = $true
            }
            if ($locked) {
                Write-Host ''
                Write-Host 'SPF LifeTwin is already running (local database is in use).' -ForegroundColor Yellow
                Write-Host 'Only one instance can open it. To restart: end java.exe in Task Manager, then launch again.' -ForegroundColor Yellow
                Write-Host ''
                exit 0
            }
        }
    }
    $cp = 'target/classes;' + (Get-Content -Raw target/classpath.txt).Trim()
    # Both streams need the encoding hint: errors are Chinese too, and a garbled error message is
    # worse than no message.
    & $java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp life.spf.LifeTwin @twinArgs
    $exitCode = $LASTEXITCODE
} finally {
    $env:DEEPSEEK_API_KEY = $priorKey
    Pop-Location
}
exit $exitCode

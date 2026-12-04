# Product self-check: the gate you can run every day.
#
# Deliberately ASCII-only. This repository has bitten us once already with a
# BOM-less .ps1 holding Chinese comments being read as ANSI and failing to
# parse, so the script speaks English and the Chinese explanation lives in
# docs/verify-checklist.md and docs/acceptance.md.
#
# Steps
#   1 java-tests    mvn -o -B test                  (offline, uses the local repo)
#   2 frontend      npm --prefix workbench run build
#   3 docs          tools/check-docx.py on the deliverables folder (skipped when absent)
#   4 live-ui       boot a throwaway workbench, run tools/check-ui.py, shut it down
#
# Usage
#   .\tools\Check-Product.ps1                 # everything
#   .\tools\Check-Product.ps1 -SkipLiveUi     # no browser, no live server
#   .\tools\Check-Product.ps1 -SkipTests      # quick UI check only
param(
    [string]$Jdk = '',
    [switch]$SkipTests,
    [switch]$SkipLiveUi,
    [switch]$SkipDocs
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$results = New-Object System.Collections.ArrayList
$startedAt = Get-Date

function Add-Result([string]$name, [bool]$ok, [string]$detail) {
    [void]$results.Add([pscustomobject]@{ Step = $name; Ok = $ok; Detail = $detail })
    $mark = if ($ok) { 'PASS' } else { 'FAIL' }
    Write-Host ("[{0}] {1} - {2}" -f $mark, $name, $detail)
}

function Invoke-Quietly([scriptblock]$action) {
    # java -version and friends write to stderr; with ErrorActionPreference=Stop
    # PowerShell turns that into a terminating NativeCommandError. Relax it just
    # for these probes.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { return (& $action 2>&1 | Out-String) } catch { return '' } finally { $ErrorActionPreference = $previous }
}

function Invoke-Captured([string]$commandLine, [string]$log) {
    # Run through cmd so the child's stderr goes into the log file instead of
    # PowerShell's error stream (which would abort under -ErrorActionPreference Stop).
    & cmd /c "$commandLine > `"$log`" 2>&1"
    return $LASTEXITCODE
}

function Get-JdkMajor([string]$jdkPath) {
    $java = Join-Path $jdkPath 'bin\java.exe'
    if (-not (Test-Path $java)) { return 0 }
    $raw = Invoke-Quietly { & $java -version }
    $m = [regex]::Match($raw, 'version "(\d+)')
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return 0
}

function Find-Jdk {
    # An existing JAVA_HOME is only trusted when it is new enough: a machine can
    # easily have an older JDK installed and this project needs 21+.
    $candidates = @()
    if ($Jdk) { $candidates += $Jdk }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += 'C:\Program Files\Java\jdk-24'
    $candidates += 'C:\Program Files\Java\jdk-21'
    foreach ($candidate in $candidates) {
        if (-not $candidate) { continue }
        if ((Get-JdkMajor $candidate) -ge 21) { return $candidate }
    }
    throw 'No JDK 21+ found. Pass -Jdk <path> or set JAVA_HOME to a JDK 21 or newer.'
}

function Find-Python {
    foreach ($candidate in @('C:\Python314\python.exe', 'python')) {
        $raw = Invoke-Quietly { & $candidate --version }
        if ($raw -match 'Python 3') { return $candidate }
    }
    return $null
}

function Find-Maven {
    if ($env:MAVEN_HOME) {
        $candidate = Join-Path $env:MAVEN_HOME 'bin\mvn.cmd'
        if (Test-Path $candidate) { return $candidate }
    }
    $onPath = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($onPath) { return $onPath.Source }
    # Fall back to the usual unpack locations: Program Files, then one level down
    # from each drive root (many people extract Maven to D:\ or a tools folder).
    $patterns = @()
    foreach ($programFiles in @($env:ProgramFiles, ${env:ProgramFiles(x86)})) {
        if ($programFiles) { $patterns += (Join-Path $programFiles 'apache-maven-*\bin\mvn.cmd') }
    }
    foreach ($drive in @(Get-PSDrive -PSProvider FileSystem -ErrorAction SilentlyContinue)) {
        $patterns += ($drive.Root + 'apache-maven-*\bin\mvn.cmd')
        $patterns += ($drive.Root + '*\apache-maven-*\*\bin\mvn.cmd')
    }
    foreach ($pattern in $patterns) {
        $hit = Get-ChildItem $pattern -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    return $null
}

Push-Location $root
try {
    # ---- 1. backend tests -------------------------------------------------
    if (-not $SkipTests) {
        $jdkHome = Find-Jdk
        $env:JAVA_HOME = $jdkHome
        $mvnCmd = Find-Maven
        if (-not $mvnCmd) {
            Add-Result 'java-tests' $false 'maven not found: set MAVEN_HOME or put mvn on PATH'
        } else {
            $log = Join-Path $env:TEMP 'lifetwin-check-mvn.log'
            $code = Invoke-Captured ('"' + $mvnCmd + '" -o -B test') $log
            $summary = (Select-String -Path $log -Pattern 'Tests run: (\d+), Failures: (\d+), Errors: (\d+)' |
                Select-Object -Last 1)
            $detail = if ($summary) { $summary.Matches[0].Value } else { "exit $code, see $log" }
            Add-Result 'java-tests' ($code -eq 0) $detail
        }
    }

    # ---- 2. frontend build ------------------------------------------------
    $npmLog = Join-Path $env:TEMP 'lifetwin-check-npm.log'
    $npmCode = Invoke-Captured 'npm.cmd --prefix workbench run build' $npmLog
    $dist = Join-Path $root 'workbench\dist\index.html'
    $built = Test-Path $dist
    Add-Result 'frontend-build' (($npmCode -eq 0) -and $built) $(if ($built) { 'dist/index.html present' } else { "exit $npmCode, no dist" })

    # ---- 3. document format ----------------------------------------------
    if (-not $SkipDocs) {
        # Discover the deliverables folder by content, not by name: the folder
        # is named in Chinese and this script stays ASCII-only on purpose.
        # Pick the folder holding the most .docx files and ignore dot-folders
        # (a stray cache folder with one document must not win).
        $deliverables = Get-ChildItem $root -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notlike '.*' } |
            ForEach-Object {
                [pscustomobject]@{
                    Dir   = $_
                    Count = @(Get-ChildItem $_.FullName -Filter *.docx -ErrorAction SilentlyContinue).Count
                }
            } |
            Where-Object { $_.Count -gt 0 } |
            Sort-Object Count -Descending |
            Select-Object -First 1
        if ($deliverables) { $deliverables = $deliverables.Dir }
        if ($deliverables) {
            $python = Find-Python
            if ($python) {
                $docLog = Join-Path $env:TEMP 'lifetwin-check-docx.log'
                $docCode = Invoke-Captured ('"' + $python + '" -X utf8 "' +
                    (Join-Path $root 'tools\check-docx.py') + '" "' + $deliverables.FullName + '"') $docLog
                $count = (Select-String -Path $docLog -Pattern '^---').Count
                Add-Result 'docx-format' ($docCode -eq 0) "$count files, exit $docCode"
            } else {
                Add-Result 'docx-format' $true 'python not found, skipped'
            }
        } else {
            Add-Result 'docx-format' $true 'no deliverables folder, skipped'
        }
    }

    # ---- 4. live UI -------------------------------------------------------
    if (-not $SkipLiveUi) {
        $python = Find-Python
        if (-not $python) {
            Add-Result 'live-ui' $true 'python not found, skipped'
        } else {
            $ws = Join-Path $env:TEMP ('lifetwin-check-ws-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
            New-Item -ItemType Directory -Force -Path $ws | Out-Null
            $data = Join-Path $env:TEMP ('lifetwin-check-data-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
            $out = Join-Path $env:TEMP 'lifetwin-check-workbench.log'
            $savedData = $env:LIFETWIN_DATA
            $env:LIFETWIN_DATA = $data
            $launcher = Join-Path $root 'lifetwin.ps1'
            Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden -ArgumentList @(
                '-NoProfile', '-Command', "& '$launcher' workbench '$ws' *> '$out'") | Out-Null
            $url = $null
            for ($i = 0; $i -lt 40 -and -not $url; $i++) {
                Start-Sleep -Seconds 1
                if (Test-Path $out) {
                    $hit = Select-String -Path $out -Pattern 'http://127\.0\.0\.1:(\d+)' -ErrorAction SilentlyContinue |
                        Select-Object -First 1
                    if ($hit) { $url = $hit.Matches[0].Value }
                }
            }
            if (-not $url) {
                Add-Result 'live-ui' $false 'workbench did not report a URL within 40s'
            } else {
                $port = ($url -split ':')[-1].TrimEnd('/')
                $shots = Join-Path $env:TEMP ('lifetwin-check-shots-' + $port)
                $uiLog = Join-Path $env:TEMP 'lifetwin-check-ui.log'
                $uiCode = Invoke-Captured ('"' + $python + '" -X utf8 "' +
                    (Join-Path $root 'tools\check-ui.py') + '" ' + $port + ' "' + $shots + '"') $uiLog
                # check-ui exits 1 when any page or tab reported a problem, so the
                # exit code alone is the verdict; the log is kept for eyeballing.
                Add-Result 'live-ui' ($uiCode -eq 0) "exit $uiCode, log: $uiLog"
            }
            # Stop only the throwaway instance: match the java process holding our temp workspace.
            Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
                Where-Object { $_.CommandLine -and $_.CommandLine.Contains($ws) } |
                ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
            $env:LIFETWIN_DATA = $savedData
            Remove-Item -Recurse -Force $ws -ErrorAction SilentlyContinue
            Remove-Item -Recurse -Force $data -ErrorAction SilentlyContinue
        }
    }
} finally {
    Pop-Location
}

# ---- summary -------------------------------------------------------------
$failed = @($results | Where-Object { -not $_.Ok })
$elapsed = [int]((Get-Date) - $startedAt).TotalSeconds
Write-Host ''
Write-Host ('-' * 52)
if ($failed.Count -eq 0) {
    Write-Host ("ALL PASS  ({0} steps, {1}s)" -f $results.Count, $elapsed)
    exit 0
} else {
    Write-Host ("FAILED    ({0} of {1} steps, {2}s)" -f $failed.Count, $results.Count, $elapsed)
    foreach ($row in $failed) { Write-Host ("  - {0}: {1}" -f $row.Step, $row.Detail) }
    exit 1
}

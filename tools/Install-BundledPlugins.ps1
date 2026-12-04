# Build the bundled plugins and copy them into extensions/lib.
#
#   .\tools\Install-BundledPlugins.ps1                  core install + both plugin jars
#   .\tools\Install-BundledPlugins.ps1 -CoreInstalled   skip the core install (already done)
#   .\tools\Install-BundledPlugins.ps1 -Jdk 'C:\...\jdk-21'
#
# NOTE: keep this file ASCII-only. Windows PowerShell reads a BOM-less .ps1 as ANSI,
# so non-ASCII comments break parsing on some machines.
param([string]$Jdk = $env:JAVA_HOME, [switch]$CoreInstalled)
$ErrorActionPreference = 'Stop'
$oldJdk = $env:JAVA_HOME
$oldPath = $env:PATH
Push-Location (Split-Path $PSScriptRoot)
try {
    if ($Jdk) { $env:JAVA_HOME = $Jdk }
    # Resolve Maven the same way lifetwin.ps1 does: PATH first, then MAVEN_HOME / M2_HOME.
    # A bare 'mvn.cmd' silently depends on PATH, which is how "the plugins never install"
    # happens on machines where Maven was only pointed at by an environment variable.
    $mvn = $null
    $found = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($found) { $mvn = $found.Source }
    if (!$mvn -and $env:LIFETWIN_MAVEN -and (Test-Path -LiteralPath $env:LIFETWIN_MAVEN)) { $mvn = $env:LIFETWIN_MAVEN }
    foreach ($var in @('MAVEN_HOME', 'M2_HOME')) {
        if ($mvn) { break }
        # Not 'home': HOME is a read-only PowerShell variable and assigning it throws.
        $mavenHome = [Environment]::GetEnvironmentVariable($var)
        if (!$mavenHome) { continue }
        foreach ($leaf in @('bin/mvn.cmd', 'mvn.cmd')) {
            $candidate = Join-Path $mavenHome $leaf
            if (Test-Path -LiteralPath $candidate) { $mvn = $candidate; break }
        }
    }
    if (!$mvn) {
        throw 'Maven was not found. Put mvn.cmd on PATH, or set MAVEN_HOME / LIFETWIN_MAVEN, and run this again.'
    }
    $env:PATH = (Split-Path $mvn) + ';' + $env:PATH
    if (!$CoreInstalled) {
        & $mvn -q -DskipTests install
        if ($LASTEXITCODE) { throw 'Failed to install the LifeTwin core dependency.' }
    }
    $lib = New-Item -ItemType Directory -Path 'extensions/lib' -Force
    foreach ($name in 'lifecore-coursework', 'lifecore-qq') {
        $module = Join-Path 'plugins' $name
        & $mvn -q -f "$module/pom.xml" verify
        if ($LASTEXITCODE) { throw "Failed to package $name." }
        # Take whatever version the pom produced instead of hardcoding one: renaming the
        # project version must not turn into "the jar was not found".
        $artifact = Get-ChildItem -Path (Join-Path $module "target/$name-*.jar") -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notmatch 'sources|javadoc|original-' } |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (!$artifact) { throw "Packaging $name produced no jar under $module/target." }
        $destination = Join-Path $lib.FullName "$name.jar"
        if (!(Test-Path -LiteralPath $destination) -or (Get-FileHash $artifact.FullName).Hash -ne (Get-FileHash $destination).Hash) {
            Copy-Item -LiteralPath $artifact.FullName -Destination $destination -Force
        }
    }
    New-Item -ItemType Directory -Force target | Out-Null
    Set-Content target/bundled-plugins.ready '1'
} finally {
    $env:JAVA_HOME = $oldJdk
    $env:PATH = $oldPath
    Pop-Location
}

param([string]$Jdk = $env:JAVA_HOME, [switch]$Office)
$ErrorActionPreference = 'Stop'
$previousJava = $env:JAVA_HOME
Push-Location (Split-Path $PSScriptRoot)
try {
    if ($Jdk) { $env:JAVA_HOME = $Jdk }
    & mvn -ntp clean install dependency:build-classpath '-Dmdep.outputFile=target/classpath.txt'
    if ($LASTEXITCODE) { throw 'Java integration tests or framework packaging failed' }
    & "$PSScriptRoot/Install-BundledPlugins.ps1" -Jdk $env:JAVA_HOME -CoreInstalled
    & mvn -ntp -f examples/embed/pom.xml clean compile org.codehaus.mojo:exec-maven-plugin:3.5.0:java '-Dexec.mainClass=demo.Example'
    if ($LASTEXITCODE) { throw 'External SDK consumer failed' }
    & mvn -ntp -f desktop-mcp/pom.xml clean package
    if ($LASTEXITCODE) { throw 'Desktop MCP packaging failed' }
    $java = Join-Path $env:JAVA_HOME 'bin/java.exe'
    $check = @('desktop-mcp/tests/protocol_test.py','--java',$java)
    if ($Office) { $check += '--office' }
    & python @check
    if ($LASTEXITCODE) { throw 'MCP protocol integration failed' }
    & npm.cmd --prefix workbench ci --no-audit --no-fund
    if ($LASTEXITCODE) { throw 'Locked frontend dependency installation failed' }
    & npm.cmd --prefix workbench run build
    if ($LASTEXITCODE) { throw 'Frontend production build failed' }
} finally {
    $env:JAVA_HOME = $previousJava
    Pop-Location
}

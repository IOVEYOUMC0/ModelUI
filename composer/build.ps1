param([string]$Jdk)
$ErrorActionPreference = 'Stop'
if ($Jdk) { $env:JAVA_HOME = $Jdk }
$root = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $root
try {
    & (Join-Path $root 'gradlew.bat') --console=plain :modelui-composer:jar
    if ($LASTEXITCODE -ne 0) { throw 'ModelUI Composer build failed' }
    Copy-Item -LiteralPath (Join-Path $root 'composer\build\libs\ModelUI-Composer.jar') `
        -Destination (Join-Path $PSScriptRoot 'ModelUI-Composer.jar') -Force
    Get-Item -LiteralPath (Join-Path $PSScriptRoot 'ModelUI-Composer.jar') | Select-Object FullName, Length
} finally {
    Pop-Location
}

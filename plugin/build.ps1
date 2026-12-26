param(
    [string]$Server,
    [string]$Jdk,
    [string]$Jimfs
)
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
if ($Jdk) {
    $env:JAVA_HOME = $Jdk
}
$serverLibs = Join-Path $PSScriptRoot '..\build\paper-libs'
$gradleArgs = @('--console=plain', '--max-workers=2', ':modelui-plugin:jar')
if (Test-Path -LiteralPath $serverLibs -PathType Container) {
    $gradleArgs += "-PpaperLibs=$((Resolve-Path -LiteralPath $serverLibs).Path)"
}
if ($Server) {
    Write-Warning '-Server is retained for command compatibility; Paper is resolved from Gradle or build/paper-libs.'
}
if ($Jimfs) {
    Write-Warning '-Jimfs is no longer used by the Java converter tests.'
}
Push-Location -LiteralPath $root
try {
    & (Join-Path $root 'gradlew.bat') @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'ModelUI plugin build failed' }
    Copy-Item -LiteralPath (Join-Path $root 'plugin\build\libs\ModelUILab.jar') `
        -Destination (Join-Path $PSScriptRoot 'ModelUILab.jar') -Force
    Get-Item -LiteralPath (Join-Path $PSScriptRoot 'ModelUILab.jar') | Select-Object FullName, Length
} finally {
    Pop-Location
}

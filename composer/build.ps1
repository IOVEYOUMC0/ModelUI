param([string]$Jdk)
$ErrorActionPreference = 'Stop'

# The composer has no dependencies. Any JDK from 21 on builds it.
$folders = @($Jdk, $env:JAVA_HOME)
$folders += 'Zulu', 'Java', 'Eclipse Adoptium', 'Microsoft', 'BellSoft', 'Amazon Corretto', 'Semeru' | ForEach-Object { Join-Path $env:ProgramFiles "$_\*" }
$folders += (Join-Path $HOME '.jdks\*'), (Join-Path $HOME '.gradle\jdks\*')
$command = Get-Command javac.exe -ErrorAction SilentlyContinue | Select-Object -First 1
if ($command) { $folders += Split-Path -Parent (Split-Path -Parent $command.Source) }
$home21 = $folders | Where-Object { $_ } | ForEach-Object { Get-Item -Path $_ -ErrorAction SilentlyContinue } | Where-Object {
    (Test-Path -LiteralPath (Join-Path $_.FullName 'bin\javac.exe')) -and (Test-Path -LiteralPath (Join-Path $_.FullName 'release')) -and
    (Get-Content -LiteralPath (Join-Path $_.FullName 'release') -Raw) -match 'JAVA_VERSION="(\d+)' -and [int]$Matches[1] -ge 21
} | Select-Object -First 1
if (-not $home21) { throw 'JDK 21 or newer not found. Pass -Jdk or set JAVA_HOME.' }
$bin = Join-Path $home21.FullName 'bin'
Write-Host "JDK        $($home21.FullName)"

$build = (New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot 'build') -Force).FullName
$stage = (New-Item -ItemType Directory -Path (Join-Path $build ([guid]::NewGuid().ToString('N')))).FullName
$classes = Join-Path $stage 'classes'
$tests = Join-Path $stage 'test'
$jar = Join-Path $stage 'ModelUI-Composer.jar'
$options = @('--release', '21', '-encoding', 'UTF-8', '-proc:none', '-Xlint:all', '-Werror')

Push-Location -LiteralPath $PSScriptRoot
try {
    & (Join-Path $bin 'javac.exe') @options -d $classes @(Get-ChildItem -LiteralPath 'src' -Recurse -Filter '*.java' | ForEach-Object FullName)
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }
    Copy-Item -LiteralPath 'src\adapters' -Destination $classes -Recurse
    & (Join-Path $bin 'javac.exe') @options -classpath $classes -d $tests @(Get-ChildItem -LiteralPath 'test' -Recurse -Filter '*.java' | ForEach-Object FullName)
    if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }
    & (Join-Path $bin 'java.exe') '-Dstdout.encoding=UTF-8' -classpath "$tests;$classes" 'lab.modelui.composer.ComposerTest'
    if ($LASTEXITCODE -ne 0) { throw 'Test failed' }

    $manifest = Join-Path $stage 'manifest.txt'
    [IO.File]::WriteAllText($manifest, "Main-Class: lab.modelui.composer.Main`nEnable-Native-Access: ALL-UNNAMED`n")
    & (Join-Path $bin 'jar.exe') --create --date=2000-01-01T00:00:00Z --file $jar --manifest $manifest -C $classes .
    if ($LASTEXITCODE -ne 0) { throw 'Packaging failed' }
    Move-Item -LiteralPath $jar -Destination (Join-Path $PSScriptRoot 'ModelUI-Composer.jar') -Force
    Get-Item -LiteralPath 'ModelUI-Composer.jar' | Select-Object FullName, Length
} finally {
    Pop-Location
    if ((Split-Path -Parent (Resolve-Path -LiteralPath $stage).Path) -eq $build) { Remove-Item -LiteralPath $stage -Recurse -Force }
}

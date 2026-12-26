param(
    [string]$Server,
    [string]$Jdk
)
$ErrorActionPreference = 'Stop'

# Artifact and version patterns. The highest matching version wins.
$required = [ordered]@{
    'io.papermc.paper/paper-api|org.purpurmc.purpur/purpur-api' = '^26\.3(\.|-)'
    'net.kyori/adventure-api' = '^5\.'
    'net.kyori/adventure-key' = '^5\.'
    'net.md-5/bungeecord-chat' = 'deprecated'
    'com.mojang/brigadier' = '^1\.3\.'
    'org.jetbrains/annotations' = '^26\.'
    'org.jspecify/jspecify' = '^1\.'
    'com.google.guava/guava' = '^33\.'
    'org.joml/joml' = '^1\.10\.'
}

function Get-JavaMajor([string]$Path) {
    $release = Join-Path $Path 'release'
    if (-not (Test-Path -LiteralPath (Join-Path $Path 'bin\javac.exe')) -or -not (Test-Path -LiteralPath $release)) { return 0 }
    if ((Get-Content -LiteralPath $release -Raw) -match 'JAVA_VERSION="(\d+)') { return [int]$Matches[1] }
    return 0
}

function Find-Jdk {
    $folders = @($env:JAVA_HOME)
    $folders += 'Java', 'Zulu', 'Eclipse Adoptium', 'Microsoft', 'BellSoft', 'Amazon Corretto', 'Semeru' |
        ForEach-Object { Join-Path $env:ProgramFiles "$_\*" }
    $folders += (Join-Path $HOME '.jdks\*'), (Join-Path $HOME '.gradle\jdks\*')
    $command = Get-Command javac.exe -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($command) { $folders += Split-Path -Parent (Split-Path -Parent $command.Source) }
    $found = $folders | Where-Object { $_ } | ForEach-Object { Get-Item -Path $_ -ErrorAction SilentlyContinue } |
        Where-Object { (Get-JavaMajor $_.FullName) -ge 25 } | Select-Object -First 1
    if (-not $found) { throw 'JDK 25 not found. Pass -Jdk or set JAVA_HOME.' }
    return $found.FullName
}

# Both a server's libraries folder (Maven layout) and the Gradle cache name their files artifact-version.jar.
function Find-Libraries([System.IO.FileInfo[]]$Jars) {
    $missing = @()
    $picked = foreach ($entry in $required.GetEnumerator()) {
        $names = ($entry.Key -split '\|' | ForEach-Object { [regex]::Escape(($_ -split '/')[1]) }) -join '|'
        $best = $Jars | Where-Object {
            $_.Name -match "^(?:$names)-(\d.*)\.jar$" -and $Matches[1] -match $entry.Value -and $_.Name -notmatch '-(sources|javadoc)\.jar$'
        } | Sort-Object { [regex]::Replace($_.Name, '\d+', { $args[0].Value.PadLeft(9, '0') }) } | Select-Object -Last 1
        if ($best) { $best.FullName } else { $missing += $entry.Key }
    }
    return [pscustomobject]@{ Files = @($picked); Missing = $missing }
}

function Find-Dependencies {
    $servers = if ($Server) { @($Server) } else {
        if ($env:MODELUI_SERVER) { @($env:MODELUI_SERVER) } else { @() }
    }
    $notes = @()
    foreach ($folder in $servers) {
        $libs = Join-Path $folder 'libraries'
        if (-not (Test-Path -LiteralPath $libs -PathType Container)) { $notes += "$libs does not exist"; continue }
        $result = Find-Libraries @(Get-ChildItem -LiteralPath $libs -Recurse -Filter '*.jar' -File)
        if (-not $result.Missing) { Write-Host "Libraries  $libs"; return $result.Files }
        $notes += "$libs lacks $($result.Missing -join ', ')"
    }
    if (-not $Server) {
        $gradle = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
        $cache = Join-Path $gradle 'caches\modules-2\files-2.1'
        $folders = $required.Keys -split '\|' | ForEach-Object { Join-Path $cache $_ } | Where-Object { Test-Path -LiteralPath $_ }
        $result = Find-Libraries @($folders | ForEach-Object { Get-ChildItem -LiteralPath $_ -Recurse -Filter '*.jar' -File })
        if (-not $result.Missing) { Write-Host "Libraries  $cache"; return $result.Files }
        $notes += "$cache lacks $($result.Missing -join ', ')"
    }
    throw "Missing libraries. Pass -Server <folder of a Paper or Purpur 26.3 server that was started once>.`n$($notes -join "`n")"
}

if (-not $Jdk) { $Jdk = Find-Jdk }
elseif ((Get-JavaMajor $Jdk) -lt 25) { throw "Not a JDK 25 folder: $Jdk" }
Write-Host "JDK        $Jdk"
$dependencies = @(Find-Dependencies)
$dependencies | ForEach-Object { Write-Host "           $(Split-Path -Leaf $_)" }

$src = Join-Path $PSScriptRoot 'src'
$composer = Join-Path $PSScriptRoot '..\composer\src'
$jar = Join-Path $PSScriptRoot 'ModelUILab.jar'
$build = (New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot 'build') -Force).FullName
$stage = (New-Item -ItemType Directory -Path (Join-Path $build ([guid]::NewGuid().ToString('N')))).FullName
$classes = Join-Path $stage 'classes'
$tests = Join-Path $stage 'test'
$stubs = Join-Path $stage 'stubs'
$stagedJar = Join-Path $stage 'ModelUILab.jar'
$compile = @('--release', '25', '-encoding', 'UTF-8', '-proc:none')
$classpath = $dependencies -join ';'

Push-Location -LiteralPath $PSScriptRoot
try {
    # CraftEngine is optional. Its few public types come from stubs which never reach the jar.
    & (Join-Path $Jdk 'bin\javac.exe') @compile -classpath $classpath -d $stubs @(Get-ChildItem -LiteralPath 'stubs' -Recurse -Filter '*.java' | ForEach-Object FullName)
    if ($LASTEXITCODE -ne 0) { throw 'Stub compilation failed' }
    & (Join-Path $Jdk 'bin\javac.exe') @compile -sourcepath "$src;$composer" -classpath "$classpath;$stubs" -d $classes (Join-Path $src 'lab\modelui\ModelUILab.java') (Join-Path $src 'lab\modelui\GuiTag.java')
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }
    Copy-Item -LiteralPath (Join-Path $composer 'adapters') -Destination $classes -Recurse

    $testSources = @('CatalogTest', 'WorldTagTest', 'PreviewTest', 'ExtensionApiTest', 'ConverterTest', 'CommandRouterTest')
    $testFiles = $testSources | ForEach-Object { Join-Path $PSScriptRoot "test\$_.java" }
    & (Join-Path $Jdk 'bin\javac.exe') @compile -classpath "$classes;$classpath" -d $tests @testFiles
    if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }
    foreach ($name in $testSources) {
        & (Join-Path $Jdk 'bin\java.exe') '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -classpath "$tests;$classes;$classpath" "lab.modelui.$name"
        if ($LASTEXITCODE -ne 0) { throw "Test failed: $name" }
    }

    # The optional module against every real CraftEngine in the Gradle cache.
    $gradle = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
    $cache = Join-Path $gradle 'caches\modules-2\files-2.1'
    $cores = @(Get-ChildItem -Path (Join-Path $cache 'net.momirealms\craft-engine-core\*\*\*.jar') -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^craft-engine-core-(\d+)\.(\d+).*\.jar$' -and $_.Name -notmatch 'sources|javadoc' -and [int]$Matches[1] * 100 + [int]$Matches[2] -ge 2609 })
    # What CraftEngine loads along the way. The newest jar of each artifact will do.
    $helpers = 'com.google.jimfs', 'com.google.code.gson', 'com.google.guava', 'it.unimi.dsi', 'com.mojang', 'net.kyori', 'net.momirealms\sparrow-*', 'org.apache.logging.log4j', 'com.github.ben-manes.caffeine' |
        ForEach-Object { Get-Item -Path (Join-Path $cache $(if ($_ -like '*\*') { $_ } else { "$_\*" })) -ErrorAction SilentlyContinue } |
        ForEach-Object { Get-ChildItem -LiteralPath $_.FullName -Recurse -Filter '*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc|natives' } |
            Sort-Object { [regex]::Replace($_.Name, '\d+', { $args[0].Value.PadLeft(9, '0') }) } | Select-Object -Last 1 } | ForEach-Object FullName
    if ($cores) {
        $requiredHelpers = @('com.google.jimfs', 'com.google.code.gson', 'org.apache.logging.log4j')
        $missingHelpers = @($requiredHelpers | Where-Object { -not (Test-Path -LiteralPath (Join-Path $cache $_)) })
        if ($missingHelpers.Count -gt 0) {
            Write-Host "CraftEngine integration tests skipped; missing Gradle cache artifacts: $($missingHelpers -join ', ')"
            $cores = @()
        }
    }
    if ($cores) {
        & (Join-Path $Jdk 'bin\javac.exe') @compile -classpath "$classes;$classpath;$stubs" -d $tests (Join-Path $PSScriptRoot 'test\CraftEngineTest.java') (Join-Path $PSScriptRoot '..\composer\test\lab\modelui\composer\ComposerTest.java')
        if ($LASTEXITCODE -ne 0) { throw 'CraftEngine test compilation failed' }
    } else { Write-Host 'CraftEngine integration tests skipped; the module was compiled but not tested' }
    # One process each, all at the same time.
    $runs = foreach ($core in $cores) {
        $version = $core.Directory.Parent.Name
        $bukkit = Get-ChildItem -Path (Join-Path $cache "net.momirealms\craft-engine-bukkit\$version\*\*.jar") | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Select-Object -First 1
        # Too long for a command line, so the class path goes through a file.
        $path = (@($tests, $classes, $core.FullName, $bukkit.FullName, $classpath) + $helpers -join ';').Replace('\', '/')
        $options = Join-Path $stage "craftengine-$version.txt"
        [IO.File]::WriteAllText($options, "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -classpath `"$path`" lab.modelui.CraftEngineTest $version")
        $process = Start-Process -FilePath (Join-Path $Jdk 'bin\java.exe') -ArgumentList "`"@$options`"" -NoNewWindow -PassThru -RedirectStandardOutput "$options.out" -RedirectStandardError "$options.err"
        $null = $process.Handle     # keeps the exit code readable
        [pscustomobject]@{ Version = $version; Process = $process; Output = "$options.out", "$options.err" }
    }
    foreach ($run in $runs) {
        $run.Process.WaitForExit()
        $run.Output | ForEach-Object { Get-Content -LiteralPath $_ -Encoding UTF8 } | Write-Host
    }
    $bad = @($runs | Where-Object { $_.Process.ExitCode -ne 0 })
    if ($bad) { throw "CraftEngine test failed: $($bad.Version -join ', ')" }

    # Only this invocation's freshly compiled classes may reach the plugin.
    & (Join-Path $Jdk 'bin\jar.exe') --create --date=2000-01-01T00:00:00Z --file $stagedJar -C $classes lab -C $classes adapters -C $src plugin.yml -C $src config.yml
    if ($LASTEXITCODE -ne 0) { throw 'Packaging failed' }
    Move-Item -LiteralPath $stagedJar -Destination $jar -Force
    Get-Item -LiteralPath $jar | Select-Object FullName, Length
} finally {
    Pop-Location
    if ((Split-Path -Parent (Resolve-Path -LiteralPath $stage).Path) -eq $build) {
        Remove-Item -LiteralPath $stage -Recurse -Force
    }
}

[CmdletBinding()]
param(
    [string] $Maven = 'mvn.cmd',
    [string] $MavenSettings,
    [string] $MavenRepository,
    [switch] $WithDesktopTests
)

$ErrorActionPreference = 'Stop'
if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
    throw 'This package must be built on Windows.'
}
if (-not $env:JAVA_HOME) {
    throw 'Set JAVA_HOME to a Windows x64 JDK 25.'
}

$jdkRelease = Get-Content -LiteralPath (Join-Path $env:JAVA_HOME 'release') -Raw
if ($jdkRelease -notmatch '(?m)^JAVA_VERSION="25(?:[."]|$)' -or
    $jdkRelease -notmatch '(?m)^OS_ARCH="(?:amd64|x86_64)"') {
    throw 'A Windows x64 JDK 25 is required.'
}
$jpackage = (Resolve-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/jpackage.exe')).Path
$mavenCommand = (Get-Command $Maven -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source

$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
[xml] $pom = Get-Content -LiteralPath (Join-Path $root 'pom.xml') -Raw
$version = [string] $pom.project.version
if ($version -notmatch '^(\d+\.\d+\.\d+)(?:-[A-Za-z0-9.-]+)?$') {
    throw "Unsupported application version: $version"
}
$appVersion = $Matches[1]
$target = Join-Path $root 'target'
$inputDirectory = Join-Path $target 'windows-input'
$outputDirectory = Join-Path $target 'windows'
$appName = 'MavenDependencyUpdateAnalyzer'
$image = Join-Path $outputDirectory $appName
$jarName = "$($pom.project.artifactId)-$version.jar"

$buildArguments = @('-B', '-ntp', '-Pwindows-package')
if ($MavenSettings) {
    $buildArguments += @('-s', (Resolve-Path -LiteralPath $MavenSettings).Path)
}
if ($MavenRepository) {
    $buildArguments += "-Dmaven.repo.local=$([IO.Path]::GetFullPath($MavenRepository))"
}
if ($WithDesktopTests) {
    $buildArguments += '-Dmdua.ui-tests=true'
}

Push-Location -LiteralPath $root
try {
    & $mavenCommand @buildArguments clean verify
    if ($LASTEXITCODE -ne 0) { throw "Maven verify failed with exit code $LASTEXITCODE." }

    Copy-Item -LiteralPath (Join-Path $target $jarName) -Destination $inputDirectory
    Copy-Item -LiteralPath (Join-Path $root 'LICENSE') -Destination $inputDirectory
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'THIRD_PARTY.md') -Destination $inputDirectory
    Copy-Item -LiteralPath (Join-Path $root 'README.md') -Destination $inputDirectory
    Copy-Item -LiteralPath (Join-Path $root 'docs/phasen/PHASE_6.md') -Destination $inputDirectory

    $packageArguments = @(
        '--type', 'app-image', '--name', $appName, '--app-version', $appVersion, '--input', $inputDirectory,
        '--dest', $outputDirectory, '--main-jar', $jarName, '--main-class', 'de.mdua.DesktopLauncher',
        '--icon', (Join-Path $PSScriptRoot 'app.ico'),
        '--add-modules', 'java.se,jdk.crypto.ec,jdk.unsupported,jdk.zipfs',
        # The optional dependency:tree analysis starts Maven with the bundled JDK.
        '--jlink-options', '--strip-debug --no-man-pages --no-header-files',
        '--java-options', '--enable-native-access=ALL-UNNAMED'
    )
    & $jpackage @packageArguments
    if ($LASTEXITCODE -ne 0) { throw "jpackage failed with exit code $LASTEXITCODE." }

    # jpackage marks the launcher read-only, which prevents Maven clean on Windows.
    Get-ChildItem -LiteralPath $image -File -Recurse -Force |
        Where-Object IsReadOnly |
        ForEach-Object { $_.IsReadOnly = $false }

    $archiveName = "$appName-$version-windows-x64.zip"
    $archive = Join-Path $outputDirectory $archiveName
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory($image, $archive, [IO.Compression.CompressionLevel]::Optimal, $true)
    $hash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
    Set-Content -LiteralPath "$archive.sha256" -Value "$hash  $archiveName" -Encoding Ascii
    Write-Output $archive
} finally {
    Pop-Location
}

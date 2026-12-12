[CmdletBinding()]
param(
    [string] $TestVersion,
    [string] $MavenArchive,
    [string] $MavenRepository
)

$ErrorActionPreference = 'Stop'
if (-not ($IsWindows -or $IsLinux) -or
    [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'The release must be built natively on Windows x64 or Linux x64.'
}

function Invoke-Checked([string] $File, [string[]] $Arguments) {
    & $File @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Command failed with exit code ${LASTEXITCODE}: $File" }
}

function New-ReleaseZip([string] $Path, [System.Collections.IDictionary] $Files) {
    $zip = [IO.Compression.ZipFile]::Open($Path, [IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($entry in $Files.GetEnumerator()) {
            [void] [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $entry.Value, $entry.Key)
        }
    } finally { $zip.Dispose() }
}

$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
[xml] $pom = Get-Content -LiteralPath (Join-Path $root 'pom.xml') -Raw
$version = [string] $pom.project.version
$releaseVersion = if ($TestVersion) { $TestVersion } else { $version }
if ($releaseVersion -cnotmatch '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$') {
    throw 'A stable POM version is required. Use -TestVersion to build a local test package from a snapshot.'
}

$javaVersion = (Get-Content -LiteralPath (Join-Path $root '.java-version') -Raw).Trim()
. (Join-Path $PSScriptRoot 'release-jdk.ps1')
$javacName = if ($IsWindows) { 'javac.exe' } else { 'javac' }
Assert-ReleaseJdk $env:JAVA_HOME $javaVersion $javacName
$runtime = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'java-runtime.json') -Raw | ConvertFrom-Json -AsHashtable
if ($runtime.version -cne $javaVersion) { throw 'The Temurin download pins must match .java-version.' }

$mavenVersion = [string] $pom.project.properties.'maven.version'
$archiveName = "apache-maven-$mavenVersion-bin.zip"
$checksumFile = (Get-Content -LiteralPath (Join-Path $PSScriptRoot 'maven-distribution.sha512') -Raw).Trim()
$expected = $checksumFile -split '\s+', 2
if ($expected.Count -ne 2 -or $expected[0] -cnotmatch '^[a-f0-9]{128}$' -or $expected[1] -cne $archiveName) {
    throw 'The Maven version and pinned distribution checksum disagree.'
}

$scratch = [IO.Directory]::CreateTempSubdirectory('mdua-build-').FullName
$mvnName = if ($IsWindows) { 'mvn.cmd' } else { 'mvn' }
$packagePlatform = if ($IsWindows) { 'windows-x64' } else { 'linux-x64' }
$target = Join-Path $root 'target'
$image = Join-Path $target 'release-input'
$output = Join-Path $target 'release'

Push-Location -LiteralPath $root
try {
    if (-not $MavenArchive) {
        $MavenArchive = Join-Path $scratch $archiveName
        Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$mavenVersion/$archiveName" `
            -OutFile $MavenArchive -TimeoutSec 120
    }
    if ((Get-FileHash -LiteralPath $MavenArchive -Algorithm SHA512).Hash.ToLowerInvariant() -cne $expected[0]) {
        throw 'Maven distribution SHA-512 does not match the repository pin.'
    }
    $mavenTools = Join-Path $scratch 'maven'
    Expand-Archive -LiteralPath $MavenArchive -DestinationPath $mavenTools
    $maven = Join-Path $mavenTools "apache-maven-$mavenVersion"
    $mvn = Join-Path $maven "bin/$mvnName"
    if ($IsLinux) { Invoke-Checked 'chmod' @('+x', $mvn) }
    $mvnArguments = @('-B', '-ntp')
    if ($MavenRepository) { $mvnArguments += "-Dmaven.repo.local=$([IO.Path]::GetFullPath($MavenRepository))" }
    Invoke-Checked $mvn ($mvnArguments + @('clean', 'verify'))

    $app = New-Item -ItemType Directory -Path (Join-Path $image 'app')
    Copy-Item -LiteralPath (Join-Path $target "$($pom.project.artifactId)-$version.jar") `
        -Destination (Join-Path $app.FullName 'analyzer.jar')
    Copy-Item -LiteralPath (Join-Path $root 'LICENSE') -Destination $app.FullName
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'THIRD_PARTY.md') -Destination $app.FullName
    $libraries = [ordered] @{}
    foreach ($platform in @('linux-x64', 'windows-x64')) {
        $classifier = if ($platform -eq 'linux-x64') { 'linux' } else { 'win' }
        $repositoryLayout = Join-Path $scratch $platform
        Invoke-Checked $mvn ($mvnArguments + @('org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies',
            '-DincludeScope=runtime', '-DincludeTypes=jar', '-Dmdep.useRepositoryLayout=true',
            "-DoutputDirectory=$repositoryLayout", "-Djavafx.platform=$classifier"))
        $libraries[$platform] = @(Get-ChildItem -LiteralPath $repositoryLayout -Filter '*.jar' -File -Recurse | Sort-Object Name | ForEach-Object {
            @{
                path = [IO.Path]::GetRelativePath($repositoryLayout, $_.FullName).Replace('\', '/')
                size = $_.Length
                digest = 'sha256:' + (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
            }
        })
        if (@($libraries[$platform] | Where-Object path -Like "*/javafx-graphics-*-$classifier.jar").Count -ne 1) {
            throw "The Maven dependency graph is missing JavaFX for $platform."
        }
    }
    @{
        java = $runtime.java
        maven = @{
            url = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$mavenVersion/$archiveName"
            size = (Get-Item -LiteralPath $MavenArchive).Length
            digest = 'sha256:' + (Get-FileHash -LiteralPath $MavenArchive -Algorithm SHA256).Hash.ToLowerInvariant()
        }
        libraries = $libraries
    } | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $app.FullName 'runtime-downloads.json') -Encoding utf8

    $applicationFiles = [ordered] @{}
    $records = [ordered] @{}
    foreach ($name in @('analyzer.jar', 'LICENSE', 'THIRD_PARTY.md', 'runtime-downloads.json')) {
        $file = Get-Item -LiteralPath (Join-Path $app.FullName $name)
        $entry = "app/$name"
        $applicationFiles[$entry] = $file.FullName
        $records[$entry] = @{ size = $file.Length; sha256 = (Get-FileHash -LiteralPath $file.FullName).Hash.ToLowerInvariant() }
    }
    $manifestPath = Join-Path $scratch 'package-manifest.json'
    @{ product = 'mdua'; protocol = 1; kind = 'app'; identity = $releaseVersion; files = $records } |
        ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $manifestPath -Encoding utf8
    $applicationFiles['package-manifest.json'] = $manifestPath

    $setup = Join-Path $PSScriptRoot 'setup'
    $instructions = Join-Path $scratch 'INSTALLATION.txt'
    $setupFiles = [ordered] @{
        'bootstrap.py' = Join-Path $setup 'bootstrap.py'
        'LICENSE' = Join-Path $root 'LICENSE'
        'INSTALLATION.txt' = $instructions
    }
    if ($IsWindows) {
        $setupFiles['mdua.ps1'] = Join-Path $setup 'mdua.ps1'
        $setupFiles['Installieren.cmd'] = Join-Path $setup 'Installieren.cmd'
        Set-Content -LiteralPath $instructions -Value 'ZIP entpacken und Installieren.cmd öffnen. Eine Internetverbindung ist erforderlich.' -Encoding utf8
    } else {
        $setupFiles['mdua.sh'] = Join-Path $setup 'mdua.sh'
        Set-Content -LiteralPath $instructions -Value 'ZIP entpacken und sh ./mdua.sh install ausführen. Eine Internetverbindung ist erforderlich.' -Encoding utf8
    }
    [void] [IO.Directory]::CreateDirectory($output)
    New-ReleaseZip (Join-Path $output "mdua-$releaseVersion-app.zip") $applicationFiles
    New-ReleaseZip (Join-Path $output "mdua-setup-$packagePlatform.zip") $setupFiles
    Get-ChildItem -LiteralPath $output -Filter '*.zip' -File | Sort-Object Name | ForEach-Object {
        '{0}  {1}' -f (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $_.Name
    } | Set-Content -LiteralPath (Join-Path $output 'SHA256SUMS') -Encoding ascii
    Write-Output "Release archives: $output"
} finally {
    Pop-Location
    if ([IO.Path]::GetDirectoryName($scratch) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($scratch, $true)
    }
}

[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$scripts = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$fixture = [IO.Directory]::CreateTempSubdirectory('mdua-publish-test-').FullName
$originalRepository = $env:GITHUB_REPOSITORY
$version = '1.2.3'
$tag = "v$version"
$repository = 'm-teschner/maven-dependency-update-analyzer'
$releasesApi = "repos/$repository/releases"
$releaseId = 123456
$releaseApi = "$releasesApi/$releaseId"
$remote = @{ Exists = $false; Published = $false; Creates = 0; Publishes = 0; Assets = @{}; FailUpload = $true }

function Get-TestRelease {
    @{
        id = $releaseId
        tag_name = $(if ($remote.Published) { $tag } else { 'untagged-2c6b0519c7a2a8356d49' })
        draft = -not $remote.Published
        prerelease = $false
        assets = @($remote.Assets.Values)
    }
}

function gh {
    $global:LASTEXITCODE = 0
    $command = $args -join ' '
    if ($command -ceq "api --paginate --slurp ${releasesApi}?per_page=100") {
        # A newly created draft is deliberately absent from the REST list.
        if ($remote.Published) { return '[[' + ((Get-TestRelease) | ConvertTo-Json -Compress -Depth 4) + ']]' }
        return '[[]]'
    }
    if ($args[0] -ceq 'api' -and $args[1] -ceq 'graphql' -and $command.EndsWith("-f owner=m-teschner -f name=maven-dependency-update-analyzer -f tag=$tag")) {
        $result = if ($remote.Exists) { @{ databaseId = $releaseId } }
        return @{ data = @{ repository = @{ release = $result } } } | ConvertTo-Json -Compress -Depth 5
    }
    if ($command -ceq "api repos/$repository/git/ref/tags/$tag") {
        return @{ ref = "refs/tags/$tag" } | ConvertTo-Json -Compress
    }
    if ($command -ceq "api --method POST $releasesApi -f tag_name=$tag -F draft=true -F generate_release_notes=true") {
        if ($remote.Exists) { throw 'An existing release must be reused.' }
        $remote.Creates++
        $remote.Exists = $true
        return (Get-TestRelease) | ConvertTo-Json -Compress -Depth 4
    }
    if ($command -ceq "api $releaseApi" -and $remote.Exists) {
        return (Get-TestRelease) | ConvertTo-Json -Compress -Depth 4
    }
    if ($args[0] -ceq 'api' -and $args[1] -ceq '--method' -and $args[2] -ceq 'POST' -and $remote.Exists -and -not $remote.Published) {
        $file = Get-Item -LiteralPath $args[7]
        if ($args[3] -cne "https://uploads.github.com/$releaseApi/assets?name=$($file.Name)" -or
            ($args[4..6] -join ' ') -cne '--header Content-Type: application/zip --input' -or $args[8] -cne '--silent' -or
            $remote.Assets.ContainsKey($file.Name)) {
            throw 'The verified file must be uploaded once to the identified draft.'
        }
        if ($remote.FailUpload -and $remote.Assets.Count -eq 1) {
            $global:LASTEXITCODE = 1
            return
        }
        $digest = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        $remote.Assets[$file.Name] = @{ name = $file.Name; state = 'uploaded'; digest = "sha256:$digest"; size = $file.Length }
        return
    }
    if ($command -ceq "api --method PATCH $releaseApi -f tag_name=$tag -F draft=false -f make_latest=true" -and
        $remote.Assets.Count -eq 5 -and -not $remote.Published) {
        $remote.Publishes++
        $remote.Published = $true
        return (Get-TestRelease) | ConvertTo-Json -Compress -Depth 4
    }
    throw "Unexpected GitHub CLI call: $command"
}

function New-TestAssets([string] $Platform) {
    $directory = (New-Item -ItemType Directory -Path (Join-Path $fixture $Platform)).FullName
    $checksums = foreach ($name in @("mdua-$version-app.zip", "mdua-deps-$Platform.zip", "mdua-setup-$Platform.zip")) {
        $path = Join-Path $directory $name
        Set-Content -LiteralPath $path -Value "$Platform/$name"
        $digest = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
        "$digest  $name"
    }
    Set-Content -LiteralPath (Join-Path $directory 'SHA256SUMS') -Value $checksums
    return $directory
}

try {
    $env:GITHUB_REPOSITORY = $repository
    $fixtureScripts = (New-Item -ItemType Directory -Path (Join-Path $fixture 'scripts')).FullName
    Copy-Item -LiteralPath (Join-Path $scripts 'publiziere-release.ps1'), (Join-Path $scripts 'release-common.ps1') -Destination $fixtureScripts
    Set-Content -LiteralPath (Join-Path $fixture 'pom.xml') -Value @"
<project>
  <groupId>de.mdua</groupId>
  <artifactId>maven-dependency-update-analyzer</artifactId>
  <version>$version</version>
</project>
"@
    $publish = Join-Path $fixtureScripts 'publiziere-release.ps1'
    $windows = New-TestAssets 'windows-x64'
    $linux = New-TestAssets 'linux-x64'
    $parameters = @{ Tag = $tag; WindowsAssets = $windows; LinuxAssets = $linux }

    try { & $publish @parameters } catch {
        if ($_.Exception.Message -cne 'Command failed with exit code 1: gh api') { throw }
    }
    if ($remote.Creates -ne 1 -or $remote.Assets.Count -ne 1 -or $remote.Published) {
        throw 'An interrupted upload must leave the new release as a partially uploaded draft.'
    }

    $appAsset = $remote.Assets["mdua-$version-app.zip"]
    $originalDigest = $appAsset.digest
    $appAsset.digest = 'sha256:incorrect'
    try { & $publish @parameters } catch {
        if ($_.Exception.Message -cne "Existing release asset disagrees with the verified distribution: $($appAsset.name)") { throw }
    }
    if ($remote.Published -or $remote.Assets.Count -ne 1) { throw 'A conflicting draft must be rejected before uploading or publishing.' }

    $appAsset.digest = $originalDigest
    $remote.FailUpload = $false
    & $publish @parameters
    & $publish @parameters
    if ($remote.Creates -ne 1 -or $remote.Publishes -ne 1 -or -not $remote.Published) {
        throw 'Rerunning must complete the original draft and leave a verified published release in place.'
    }
} finally {
    $env:GITHUB_REPOSITORY = $originalRepository
    if ([IO.Path]::GetDirectoryName($fixture) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($fixture, $true)
    }
}

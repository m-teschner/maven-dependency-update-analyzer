[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Tag,
    [Parameter(Mandatory)] [string] $WindowsAssets,
    [Parameter(Mandatory)] [string] $LinuxAssets
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-common.ps1')
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$version = Get-MduaVersion $root
if ($env:GITHUB_REPOSITORY -cne $MduaRepository -or $version -cnotmatch $MduaVersion -or $Tag -cne "v$version") {
    throw 'The repository, release tag and stable POM version must match.'
}

$windows = @(Get-MduaReleaseFiles $WindowsAssets 'windows-x64' $version)
$linux = @(Get-MduaReleaseFiles $LinuxAssets 'linux-x64' $version)
$files = $linux + @($windows | Where-Object Name -NotLike '*-app.zip')

function Get-Releases {
    $json = (Invoke-ReleaseCommand 'gh' @('api', '--paginate', '--slurp', "repos/$MduaRepository/releases?per_page=100")) -join "`n"
    $pages = ConvertFrom-Json -InputObject $json -NoEnumerate
    foreach ($page in $pages) { foreach ($entry in $page) { $entry } }
}

function Approve-AssetSet($Release, [switch] $AllowMissing) {
    $assets = @($Release.assets)
    foreach ($uploaded in $assets) {
        $local = $files | Where-Object Name -CEQ $uploaded.name
        if (-not $local -or $uploaded.state -cne 'uploaded' -or $uploaded.digest -cne $local.Digest -or $uploaded.size -ne $local.Size) {
            throw "Existing release asset disagrees with the verified distribution: $($uploaded.name)"
        }
    }
    if (-not $AllowMissing -and $assets.Count -ne $files.Count) { throw 'Incomplete GitHub release assets.' }
    if (@($assets.name | Sort-Object -Unique).Count -ne $assets.Count) { throw 'Duplicate GitHub release assets.' }
}

$releases = @(Get-Releases)
$current = $releases | Where-Object tag_name -CEQ $Tag
if ($current -and -not $current.draft) {
    if ($current.prerelease) { throw 'The tag already has a prerelease.' }
    Approve-AssetSet $current
    Write-Output "Verified existing release $Tag."
    return
}
foreach ($other in $releases) {
    $otherVersion = ([string] $other.tag_name) -creplace '^v', ''
    if (-not $other.prerelease -and -not $other.draft -and $otherVersion -cmatch $MduaVersion -and
        [version] $otherVersion -ge [version] $version) {
        throw "Release $Tag would regress the stable channel from $($other.tag_name)."
    }
}
if (-not $current) {
    Invoke-ReleaseCommand 'gh' @('release', 'create', $Tag, '--repo', $MduaRepository, '--verify-tag', '--draft', '--generate-notes')
    $current = Get-Releases | Where-Object tag_name -CEQ $Tag
}
if (-not $current -or -not $current.draft -or $current.prerelease) { throw 'Expected a stable release draft.' }
Approve-AssetSet $current -AllowMissing
foreach ($file in $files) {
    if ($file.Name -cnotin @($current.assets.name)) {
        Invoke-ReleaseCommand 'gh' @('release', 'upload', $Tag, $file.Path, '--repo', $MduaRepository)
    }
}
$current = (Invoke-ReleaseCommand 'gh' @('api', "repos/$MduaRepository/releases/$($current.id)")) | ConvertFrom-Json
Approve-AssetSet $current
Invoke-ReleaseCommand 'gh' @('release', 'edit', $Tag, '--repo', $MduaRepository, '--verify-tag', '--draft=false', '--latest')

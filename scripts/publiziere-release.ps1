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
$repositoryApi = "repos/$MduaRepository"
$releasesApi = "$repositoryApi/releases"

function Invoke-ReleaseApi([string[]] $Arguments) {
    $json = (Invoke-ReleaseCommand 'gh' (@('api') + $Arguments)) -join "`n"
    ConvertFrom-Json -InputObject $json
}

function Get-Releases {
    $json = (Invoke-ReleaseCommand 'gh' @('api', '--paginate', '--slurp', "${releasesApi}?per_page=100")) -join "`n"
    $pages = ConvertFrom-Json -InputObject $json -NoEnumerate
    foreach ($page in $pages) { foreach ($entry in $page) { $entry } }
}

function Find-ReleaseByPendingTag {
    $owner, $name = $MduaRepository -split '/'
    $query = 'query($owner: String!, $name: String!, $tag: String!) { repository(owner: $owner, name: $name) { release(tagName: $tag) { databaseId } } }'
    $lookup = Invoke-ReleaseApi @('graphql', '-f', "query=$query", '-f', "owner=$owner", '-f', "name=$name", '-f', "tag=$Tag")
    if ($null -eq $lookup.data.repository) { throw 'GitHub could not look up the release repository.' }
    $release = $lookup.data.repository.release
    if ($null -ne $release) {
        if ($release.databaseId -cnotmatch '^[1-9][0-9]*$') { throw 'GitHub returned an invalid release ID.' }
        Invoke-ReleaseApi @("$releasesApi/$($release.databaseId)")
    }
}

function Assert-RemoteTag {
    $reference = Invoke-ReleaseApi @("$repositoryApi/git/ref/tags/$Tag")
    if ($reference.ref -cne "refs/tags/$Tag") { throw "GitHub did not return the existing tag $Tag." }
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
$matchesByTag = @($releases | Where-Object tag_name -CEQ $Tag)
if ($matchesByTag.Count -gt 1) { throw "More than one GitHub release matches $Tag." }
$current = $matchesByTag | Select-Object -First 1
if (-not $current) { $current = Find-ReleaseByPendingTag }
if ($current -and $current.draft -eq $false) {
    if ($current.tag_name -cne $Tag -or $current.prerelease -ne $false) { throw "Expected a stable release for $Tag." }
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
    Assert-RemoteTag
    # The creation response identifies the draft even before the release list shows it.
    $current = Invoke-ReleaseApi @('--method', 'POST', $releasesApi, '-f', "tag_name=$Tag",
        '-F', 'draft=true', '-F', 'generate_release_notes=true')
}
if ($current.id -cnotmatch '^[1-9][0-9]*$' -or $current.draft -ne $true -or $current.prerelease -ne $false) {
    throw "Expected a stable release draft for $Tag."
}
$releaseApi = "$releasesApi/$($current.id)"
Approve-AssetSet $current -AllowMissing
foreach ($file in $files) {
    if ($file.Name -cnotin @($current.assets.name)) {
        $upload = "https://uploads.github.com/$releaseApi/assets?name=$($file.Name)"
        Invoke-ReleaseCommand 'gh' @('api', '--method', 'POST', $upload, '--header', 'Content-Type: application/zip',
            '--input', $file.Path, '--silent')
    }
}
$verified = Invoke-ReleaseApi @($releaseApi)
if ($verified.id -ne $current.id -or $verified.draft -ne $true -or $verified.prerelease -ne $false) {
    throw "The GitHub release draft for $Tag changed during upload."
}
Approve-AssetSet $verified
Assert-RemoteTag
$published = Invoke-ReleaseApi @('--method', 'PATCH', $releaseApi, '-f', "tag_name=$Tag",
    '-F', 'draft=false', '-f', 'make_latest=true')
if ($published.id -ne $current.id -or $published.tag_name -cne $Tag -or $published.draft -ne $false -or $published.prerelease -ne $false) {
    throw "GitHub did not confirm the stable release $Tag."
}
Write-Output "Published release $Tag."

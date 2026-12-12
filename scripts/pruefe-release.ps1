[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Tag,
    [Parameter(Mandatory)] [string] $DefaultBranch
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-common.ps1')
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$version = Get-MduaVersion $root
if ($env:GITHUB_REPOSITORY -cne $MduaRepository -or $version -cnotmatch $MduaVersion -or $Tag -cne "v$version") {
    throw 'The repository, release tag and stable POM version must match.'
}
Push-Location -LiteralPath $root
try {
    Invoke-ReleaseCommand 'git' @('check-ref-format', "refs/heads/$DefaultBranch")
    $head = Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')
    $tagCommit = Invoke-ReleaseCommand 'git' @('rev-parse', '--verify', "refs/tags/$Tag^{commit}")
    if ($head -cne $tagCommit) { throw 'The checkout must match the release tag.' }
    if (Invoke-ReleaseCommand 'git' @('status', '--porcelain=v1', '--untracked-files=all')) { throw 'The release checkout must be clean.' }
    Invoke-ReleaseCommand 'git' @('merge-base', '--is-ancestor', $head, "refs/remotes/origin/$DefaultBranch")
} finally { Pop-Location }

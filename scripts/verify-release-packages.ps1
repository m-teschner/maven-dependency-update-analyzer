[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Version,
    [Parameter(Mandatory)] [string] $PlatformAssets,
    [Parameter(Mandatory)] [string] $LinuxAssets
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-common.ps1')
if ($Version -cnotmatch $MduaVersion) { throw 'A stable package version is required.' }
$platform = if ($IsWindows) { 'windows-x64' } else { 'linux-x64' }
$files = @(Get-MduaReleaseFiles $PlatformAssets $platform $Version)
$shared = @(Get-MduaReleaseFiles $LinuxAssets 'linux-x64' $Version)
$setup = ($files | Where-Object Name -CEQ "mdua-setup-$platform.zip").Path
$app = ($shared | Where-Object Name -CEQ "mdua-$Version-app.zip").Path
$deps = ($files | Where-Object Name -CEQ "mdua-deps-$platform.zip").Path

$directory = [IO.Directory]::CreateTempSubdirectory('mdua-verify-').FullName
try {
    Expand-Archive -LiteralPath $setup -DestinationPath $directory
    $launcher = Join-Path $directory $(if ($IsWindows) { 'mdua.exe' } else { 'mdua' })
    $smokeArguments = @('smoke', '-version', $Version, '-app', $app, '-deps', $deps)
    if ($IsWindows) {
        Invoke-ReleaseCommand $launcher $smokeArguments
    } else {
        Invoke-ReleaseCommand 'chmod' @('+x', $launcher)
        Invoke-ReleaseCommand 'xvfb-run' (@('-a', $launcher) + $smokeArguments)
    }
} finally {
    if ([IO.Path]::GetDirectoryName($directory) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($directory, $true)
    }
}

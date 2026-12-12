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

$directory = [IO.Directory]::CreateTempSubdirectory('mdua-verify-').FullName
try {
    Expand-Archive -LiteralPath $setup -DestinationPath $directory
    $launcher = Join-Path $directory $(if ($IsWindows) { 'mdua.ps1' } else { 'mdua.sh' })
    $expectedSetup = @('bootstrap.py', 'INSTALLATION.txt', 'LICENSE')
    $expectedSetup += if ($IsWindows) { @('mdua.ps1', 'Installieren.cmd') } else { 'mdua.sh' }
    if (Compare-Object @((Get-ChildItem -LiteralPath $directory -Force).Name) $expectedSetup -CaseSensitive) {
        throw "Unexpected setup files for $platform."
    }
    $smokeArguments = @('smoke', '-root', (Join-Path $directory 'test-installation'), '-version', $Version, '-app', $app)
    if ($IsWindows) {
        $powershell = Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'
        Invoke-ReleaseCommand $powershell (@('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $launcher) + $smokeArguments)
    } else {
        Invoke-ReleaseCommand 'xvfb-run' (@('-a', 'sh', $launcher) + $smokeArguments)
    }
} finally {
    if ([IO.Path]::GetDirectoryName($directory) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($directory, $true)
    }
}

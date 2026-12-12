$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../packaging/release-jdk.ps1')

function Set-TestJdkRelease([string] $Version, [string] $RuntimeVersion, [string] $Architecture, [string] $Newline) {
    $content = @(
        'IMPLEMENTOR="Eclipse Adoptium"'
        "JAVA_VERSION=`"$Version`""
        "JAVA_RUNTIME_VERSION=`"$RuntimeVersion`""
        "OS_ARCH=`"$Architecture`""
    ) -join $Newline
    [IO.File]::WriteAllText((Join-Path $directory 'release'), $content + $Newline)
}

function Assert-RejectedJdk([string] $ExpectedMessage) {
    try { $null = Get-ReleaseJlink $directory '25.0.5+8' $jlinkName } catch {
        if ($_.Exception.Message.Contains($ExpectedMessage)) { return }
        throw
    }
    throw "The JDK check should have rejected the fixture with '$ExpectedMessage'."
}

$directory = [IO.Directory]::CreateTempSubdirectory('mdua-jdk-test-').FullName
try {
    $jlinkName = if ($IsWindows) { 'jlink.exe' } else { 'jlink' }
    $jlink = Join-Path $directory "bin/$jlinkName"
    $null = New-Item -ItemType Directory -Path (Split-Path -Parent $jlink)
    $null = New-Item -ItemType File -Path $jlink

    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'x86_64' "`n"
    if ((Get-ReleaseJlink $directory '25.0.5+8' $jlinkName) -cne $jlink) { throw 'Linux JDK metadata was rejected.' }
    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'amd64' "`r`n"
    if ((Get-ReleaseJlink $directory '25.0.5+8' $jlinkName) -cne $jlink) { throw 'Windows JDK metadata was rejected.' }
    Set-TestJdkRelease '25.0.5.1' '25.0.5.1+2-LTS' 'x86_64' "`n"
    Assert-RejectedJdk "JAVA_RUNTIME_VERSION='25.0.5.1+2-LTS'"
    Set-TestJdkRelease '25.0.5' '25.0.5+9-LTS' 'amd64' "`r`n"
    Assert-RejectedJdk "JAVA_RUNTIME_VERSION='25.0.5+9-LTS'"
    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'aarch64' "`n"
    Assert-RejectedJdk "OS_ARCH='aarch64'"
    Set-TestJdkRelease '25.0.5' '25.0.5+8' 'x86_64' "`n"
    Remove-Item -LiteralPath $jlink
    Assert-RejectedJdk "has no '$jlinkName' tool"
    Write-Output 'Exact Temurin build, platform metadata and rejection diagnostics verified.'
} finally {
    if ([IO.Path]::GetDirectoryName($directory) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($directory, $true)
    }
}

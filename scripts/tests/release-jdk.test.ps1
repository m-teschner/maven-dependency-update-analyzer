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
    try { Assert-ReleaseJdk $directory '25.0.5+8' $javacName } catch {
        if ($_.Exception.Message.Contains($ExpectedMessage)) { return }
        throw
    }
    throw "The JDK check should have rejected the fixture with '$ExpectedMessage'."
}

$directory = [IO.Directory]::CreateTempSubdirectory('mdua-jdk-test-').FullName
try {
    $javacName = if ($IsWindows) { 'javac.exe' } else { 'javac' }
    $javac = Join-Path $directory "bin/$javacName"
    $null = New-Item -ItemType Directory -Path (Split-Path -Parent $javac)
    $null = New-Item -ItemType File -Path $javac

    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'x86_64' "`n"
    Assert-ReleaseJdk $directory '25.0.5+8' $javacName
    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'amd64' "`r`n"
    Assert-ReleaseJdk $directory '25.0.5+8' $javacName
    Set-TestJdkRelease '25.0.5.1' '25.0.5.1+2-LTS' 'x86_64' "`n"
    Assert-RejectedJdk "JAVA_RUNTIME_VERSION='25.0.5.1+2-LTS'"
    Set-TestJdkRelease '25.0.5' '25.0.5+9-LTS' 'amd64' "`r`n"
    Assert-RejectedJdk "JAVA_RUNTIME_VERSION='25.0.5+9-LTS'"
    Set-TestJdkRelease '25.0.5' '25.0.5+8-LTS' 'aarch64' "`n"
    Assert-RejectedJdk "OS_ARCH='aarch64'"
    Set-TestJdkRelease '25.0.5' '25.0.5+8' 'x86_64' "`n"
    Remove-Item -LiteralPath $javac
    Assert-RejectedJdk "has no '$javacName' tool"
    Write-Output 'Exact Temurin build, platform metadata and rejection diagnostics verified.'
} finally {
    if ([IO.Path]::GetDirectoryName($directory) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath())) {
        [IO.Directory]::Delete($directory, $true)
    }
}

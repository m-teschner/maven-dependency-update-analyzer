[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$gitExecutable = (Get-Command git -CommandType Application | Select-Object -First 1).Source
$scriptDirectory = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$fixture = Join-Path (Join-Path $scriptDirectory '../target') ('release-script-test-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $fixture -Force
$fixture = (Resolve-Path -LiteralPath $fixture).Path
$remote = Join-Path $fixture 'remote.git'
$work = Join-Path $fixture 'work'
$expectedRemote = 'https://github.com/m-teschner/maven-dependency-update-analyzer.git'

function Invoke-TestGit {
    & $gitExecutable @args
    if ($LASTEXITCODE -ne 0) { throw "Git setup failed: $args" }
}

function git {
    $gitArgs = @($args)
    if ($gitArgs[0] -in @('ls-remote', 'push')) {
        $target = [Array]::IndexOf($gitArgs, $expectedRemote)
        if ($target -lt 0) { $target = [Array]::IndexOf($gitArgs, 'origin') }
        if ($target -lt 0) { throw 'Unexpected release test transport.' }
        $gitArgs[$target] = $remote
    }
    & $gitExecutable @gitArgs
}

try {
    Invoke-TestGit init -q --bare --initial-branch=main $remote
    Invoke-TestGit init -q --initial-branch=main $work
    Push-Location -LiteralPath $work
    try {
        Invoke-TestGit config user.email 'release-test@example.invalid'
        Invoke-TestGit config user.name 'Release smoke test'
        Invoke-TestGit config core.autocrlf false
        Invoke-TestGit remote add origin $expectedRemote
        $null = New-Item -ItemType Directory -Path 'scripts'
        Copy-Item -LiteralPath (Join-Path $scriptDirectory 'veroeffentliche-version.ps1'), (Join-Path $scriptDirectory 'release-common.ps1') -Destination 'scripts'
        $pom = Join-Path $work 'pom.xml'
        $snapshot = "<?xml version=`"1.0`" encoding=`"UTF-8`"?>`r`n<project xmlns=`"http://maven.apache.org/POM/4.0.0`">`r`n  <groupId>de.mdua</groupId>`r`n  <artifactId>maven-dependency-update-analyzer</artifactId>`r`n  <version>1.2.3-SNAPSHOT</version>`r`n  <dependencies><dependency><version>1.2.3-SNAPSHOT</version></dependency></dependencies>`r`n</project>`r`n"
        $utf8WithBom = New-Object Text.UTF8Encoding($true)
        [IO.File]::WriteAllText($pom, $snapshot, $utf8WithBom)
        Invoke-TestGit add -- pom.xml scripts
        Invoke-TestGit commit -qm 'Snapshot fixture'
        Invoke-TestGit push -q $remote main
        $initial = Invoke-TestGit rev-parse HEAD
        $originalHash = (Get-FileHash -LiteralPath $pom).Hash
        Set-Content -LiteralPath 'untracked.txt' -Value 'Keep this file.'

        @(& ./scripts/veroeffentliche-version.ps1) | Out-Null
        if ((Get-FileHash -LiteralPath $pom).Hash -ne $originalHash -or (Invoke-TestGit rev-parse HEAD) -cne $initial) {
            throw 'The preview changed the working tree or HEAD.'
        }

        $hook = Join-Path $remote 'hooks/update'
        [IO.File]::WriteAllText($hook, ('#!/bin/sh' + "`n" + 'test "$1" != refs/heads/main' + "`n"), (New-Object Text.UTF8Encoding($false)))
        if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
            & chmod +x $hook
            if ($LASTEXITCODE -ne 0) { throw 'Could not enable the isolated Git update hook.' }
        }
        $pushFailed = $false
        try { & ./scripts/veroeffentliche-version.ps1 -Publish } catch {
            if ($_.Exception.Message -notlike '*Tag-Push fehlgeschlagen*') { throw }
            $pushFailed = $true
        }
        if (-not $pushFailed -or (Invoke-TestGit --git-dir $remote rev-parse main) -cne $initial -or
            (Invoke-TestGit --git-dir $remote tag --list)) {
            throw 'A rejected atomic push must preserve the remote branch and leave the remote tag uncreated.'
        }
        $release = Invoke-TestGit rev-parse HEAD
        $expected = $snapshot.Replace('  <version>1.2.3-SNAPSHOT</version>', '  <version>1.2.3</version>')
        $expectedBytes = $utf8WithBom.GetPreamble() + $utf8WithBom.GetBytes($expected)
        if ([Convert]::ToBase64String([IO.File]::ReadAllBytes($pom)) -cne [Convert]::ToBase64String($expectedBytes)) {
            throw 'Only the project version may change, preserving encoding and line endings.'
        }

        Remove-Item -LiteralPath $hook
        & ./scripts/veroeffentliche-version.ps1 -Publish
        if ((Invoke-TestGit --git-dir $remote rev-parse main) -cne $release -or
            (Invoke-TestGit --git-dir $remote rev-parse 'refs/tags/v1.2.3^{commit}') -cne $release -or
            (Invoke-TestGit rev-parse 'HEAD^') -cne $initial -or
            (Invoke-TestGit diff-tree --no-commit-id --name-only -r HEAD) -cne 'pom.xml' -or
            (Get-Content -LiteralPath 'untracked.txt') -cne 'Keep this file.') {
            throw 'The release must push the existing version commit with its tag and preserve untracked files.'
        }
        & ./scripts/veroeffentliche-version.ps1 -Publish
        if ((Invoke-TestGit rev-parse HEAD) -cne $release) { throw 'Repeating a published release must preserve HEAD.' }

        [IO.File]::WriteAllText($pom, $expected.Replace('  <version>1.2.3</version>', '  <version>1.2.4</version>'), $utf8WithBom)
        Invoke-TestGit commit -qm 'Stable version from a reviewed change' -- pom.xml
        Invoke-TestGit push -q $remote main
        $stable = Invoke-TestGit rev-parse HEAD
        & ./scripts/veroeffentliche-version.ps1 -Publish
        if ((Invoke-TestGit rev-parse HEAD) -cne $stable -or
            (Invoke-TestGit --git-dir $remote rev-parse 'refs/tags/v1.2.4^{commit}') -cne $stable) {
            throw 'A stable version on the remote branch must publish a tag with no extra commit.'
        }
        Write-Output 'Preview, snapshot conversion, failed push, atomic retry and stable tag-only release verified.'
    } finally { Pop-Location }
} finally {
    if ((Get-Item -LiteralPath $fixture).Name -like 'release-script-test-*' -and
        [IO.Path]::GetDirectoryName($fixture) -eq (Resolve-Path -LiteralPath (Join-Path $scriptDirectory '../target')).Path) {
        Remove-Item -LiteralPath $fixture -Recurse -Force
    }
}

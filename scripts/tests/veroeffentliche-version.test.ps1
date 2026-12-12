[CmdletBinding()]
param([switch] $WithBom)

$ErrorActionPreference = 'Stop'
$gitExecutable = (Get-Command git -CommandType Application | Select-Object -First 1).Source
$scriptDirectory = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$fixture = Join-Path (Join-Path $scriptDirectory '../target') ('release-script-test-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $fixture -Force
$fixture = (Resolve-Path -LiteralPath $fixture).Path
$remote = Join-Path $fixture 'remote.git'
$work = Join-Path $fixture 'work'
$expectedRemote = 'https://github.com/m-teschner/maven-dependency-update-analyzer.git'
$releasePushes = New-Object 'Collections.Generic.List[object]'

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
    if ($gitArgs[0] -eq 'push') { $releasePushes.Add($gitArgs) }
    & $gitExecutable @gitArgs
}

function Assert-PublishRejected([string] $ExpectedMessage) {
    try { & ./scripts/veroeffentliche-version.ps1 -Publish } catch {
        if ($_.Exception.Message.Contains($ExpectedMessage)) { return }
        throw
    }
    throw "The release should have failed with '$ExpectedMessage'."
}

function Assert-PomBytes([string] $Version) {
    $expected = $snapshot.Replace('  <version>1.2.3-SNAPSHOT</version>', "  <version>$Version</version>")
    $expectedBytes = $utf8.GetPreamble() + $utf8.GetBytes($expected)
    if ([Convert]::ToBase64String([IO.File]::ReadAllBytes($pom)) -cne [Convert]::ToBase64String($expectedBytes)) {
        throw "Expected only the project version to change to $Version, preserving encoding and line endings."
    }
}

try {
    Invoke-TestGit init -q --bare --initial-branch=main $remote
    Invoke-TestGit init -q --initial-branch=main $work
    Push-Location -LiteralPath $work
    try {
        Invoke-TestGit config user.email 'release-test@example.invalid'
        Invoke-TestGit config user.name 'Release smoke test'
        Invoke-TestGit config core.autocrlf true
        Invoke-TestGit remote add origin $expectedRemote
        Invoke-TestGit config branch.main.remote origin
        Invoke-TestGit config branch.main.merge refs/heads/main
        $null = New-Item -ItemType Directory -Path 'scripts'
        Copy-Item -LiteralPath (Join-Path $scriptDirectory 'veroeffentliche-version.ps1'), (Join-Path $scriptDirectory 'release-common.ps1') -Destination 'scripts'
        $pom = Join-Path $work 'pom.xml'
        $snapshot = "<?xml version=`"1.0`" encoding=`"UTF-8`"?>`r`n<project xmlns=`"http://maven.apache.org/POM/4.0.0`">`r`n  <groupId>de.mdua</groupId>`r`n  <artifactId>maven-dependency-update-analyzer</artifactId>`r`n  <version>1.2.3-SNAPSHOT</version>`r`n  <dependencies><dependency><version>1.2.3-SNAPSHOT</version></dependency></dependencies>`r`n</project>`r`n"
        $utf8 = New-Object Text.UTF8Encoding($WithBom.IsPresent)
        [IO.File]::WriteAllText($pom, $snapshot, $utf8)
        Invoke-TestGit add -- pom.xml scripts
        Invoke-TestGit commit -qm 'Snapshot fixture'
        Invoke-TestGit push -q $remote main
        $initialRemote = Invoke-TestGit rev-parse HEAD
        Set-Content -LiteralPath 'development.txt' -Value 'Local changes to publish with the release.'
        Invoke-TestGit add -- development.txt
        Invoke-TestGit commit -qm 'Local development commit'
        $initial = Invoke-TestGit rev-parse HEAD
        $preview = (& ./scripts/veroeffentliche-version.ps1) -join "`n"
        Assert-PomBytes '1.2.3-SNAPSHOT'
        if ($preview -notlike '*v1.2.3*1.2.4-SNAPSHOT*' -or $releasePushes.Count -ne 0 -or
            (Invoke-TestGit rev-parse HEAD) -cne $initial -or
            (Invoke-TestGit --git-dir $remote rev-parse main) -cne $initialRemote) {
            throw 'The preview must show both versions without changing local or remote state.'
        }

        Set-Content -LiteralPath 'untracked.txt' -Value 'Keep this file.'
        Assert-PublishRejected 'als einzige uncommittete Aenderung'
        if ($releasePushes.Count -ne 0 -or (Get-Content -LiteralPath 'untracked.txt') -cne 'Keep this file.') {
            throw 'An untracked file must block publishing without changing the file.'
        }
        Remove-Item -LiteralPath 'untracked.txt'

        & ./scripts/veroeffentliche-version.ps1 -Publish
        $release = Invoke-TestGit rev-parse HEAD
        Assert-PomBytes '1.2.4-SNAPSHOT'
        if ((Invoke-TestGit --git-dir $remote rev-parse main) -cne $release -or
            (Invoke-TestGit --git-dir $remote rev-parse 'refs/tags/v1.2.3^{commit}') -cne $release -or
            (Invoke-TestGit rev-parse 'HEAD^') -cne $initial -or
            (Invoke-TestGit diff-tree --no-commit-id --name-only -r HEAD) -cne 'pom.xml' -or
            (Invoke-TestGit status --porcelain=v1) -cne ' M pom.xml' -or
            $releasePushes.Count -ne 1 -or '--atomic' -cnotin $releasePushes[0]) {
            throw 'The branch and tag must be pushed together, followed by a local, unstaged snapshot.'
        }

        $next = (Get-Content -LiteralPath $pom -Raw)
        [IO.File]::WriteAllText($pom, $next.Replace('</project>', '<!-- extra staged change --></project>'), $utf8)
        Invoke-TestGit add -- pom.xml
        [IO.File]::WriteAllText($pom, $next, $utf8)
        Assert-PublishRejected 'darf sich fuer den Release nur die Projektversion aendern'
        Invoke-TestGit add -- pom.xml

        & ./scripts/veroeffentliche-version.ps1 -Publish
        $second = Invoke-TestGit rev-parse HEAD
        Assert-PomBytes '1.2.5-SNAPSHOT'
        if ((Invoke-TestGit --git-dir $remote rev-parse 'refs/tags/v1.2.4^{commit}') -cne $second -or
            (Invoke-TestGit status --porcelain=v1) -cne ' M pom.xml' -or $releasePushes.Count -ne 2) {
            throw 'A staged snapshot-only change must be publishable and leave the next snapshot unstaged.'
        }

        Invoke-TestGit --git-dir $remote update-ref 'refs/tags/v1.2.5' $second
        Assert-PublishRejected 'Der Tag v1.2.5 ist auf GitHub bereits belegt.'
        Assert-PomBytes '1.2.5-SNAPSHOT'
        if ((Invoke-TestGit rev-parse HEAD) -cne $second -or $releasePushes.Count -ne 2 -or
            (Invoke-TestGit tag --list v1.2.5)) { throw 'An existing remote tag must block local release changes and pushing.' }
        Invoke-TestGit --git-dir $remote update-ref -d 'refs/tags/v1.2.5' $second

        Set-Content -LiteralPath 'development.txt' -Value 'Local changes still waiting for the release push.'
        Invoke-TestGit commit -qm 'Another local development commit' -- development.txt
        $beforeFailure = Invoke-TestGit rev-parse HEAD
        $hook = Join-Path $remote 'hooks/update'
        [IO.File]::WriteAllText($hook, ('#!/bin/sh' + "`n" + 'test "$1" != refs/heads/main' + "`n"), (New-Object Text.UTF8Encoding($false)))
        if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
            & chmod +x $hook
            if ($LASTEXITCODE -ne 0) { throw 'Could not enable the isolated Git update hook.' }
        }
        Assert-PublishRejected 'Release-Push fehlgeschlagen.'
        Assert-PomBytes '1.2.5'
        if ((Invoke-TestGit --git-dir $remote rev-parse main) -cne $second -or
            (Invoke-TestGit --git-dir $remote tag --list v1.2.5) -or
            (Invoke-TestGit rev-parse 'HEAD^') -cne $beforeFailure -or
            (Invoke-TestGit rev-parse 'refs/tags/v1.2.5^{commit}') -cne (Invoke-TestGit rev-parse HEAD) -or
            $releasePushes.Count -ne 3) {
            throw 'An atomic failure must keep the prepared release locally without advancing the remote or starting the next snapshot.'
        }
        Write-Output 'Preview, atomic publication, staged version changes, tag collision and local snapshot preparation verified.'
    } finally { Pop-Location }
} finally {
    if ((Get-Item -LiteralPath $fixture).Name -like 'release-script-test-*' -and
        [IO.Path]::GetDirectoryName($fixture) -eq (Resolve-Path -LiteralPath (Join-Path $scriptDirectory '../target')).Path) {
        Remove-Item -LiteralPath $fixture -Recurse -Force
    }
}

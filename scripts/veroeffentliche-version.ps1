[CmdletBinding()]
param([switch] $Publish)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-common.ps1')

function ConvertTo-ReleasePom([string] $Content, [string] $Version) {
    if ($PSVersionTable.PSEdition -eq 'Desktop') { Add-Type -AssemblyName 'System.Xml.Linq' }
    $start = if ($Content.StartsWith([string][char]0xFEFF, [StringComparison]::Ordinal)) { 1 } else { 0 }
    $source = $Content.Substring($start)
    $xml = [Xml.Linq.XDocument]::Parse($source, [Xml.Linq.LoadOptions]::SetLineInfo)
    $element = $xml.Root.Element([Xml.Linq.XName]::Get('version', $xml.Root.Name.NamespaceName))
    if ($null -eq $element -or $element.Value.Trim() -cne "$Version-SNAPSHOT") {
        throw "In der POM wurde die Projektversion $Version-SNAPSHOT erwartet."
    }
    $line = [Xml.IXmlLineInfo].GetProperty('LineNumber').GetValue($element, $null)
    $column = [Xml.IXmlLineInfo].GetProperty('LinePosition').GetValue($element, $null)
    $lineStart = 0
    if ($line -gt 1) {
        $newline = [regex]::Matches($source, '\r\n|\r|\n')[$line - 2]
        $lineStart = $newline.Index + $newline.Length
    }
    $offset = $lineStart + $column - 1
    $pattern = '\A<?version\s*>\s*' + [regex]::Escape($Version) + '(?<suffix>-SNAPSHOT)(?=\s*</version>)'
    $match = [regex]::Match($source.Substring($offset), $pattern)
    if (-not $match.Success) { throw 'Die Projektversion kann im XML-Quelltext nicht eindeutig ersetzt werden.' }
    return $Content.Remove($start + $offset + $match.Groups['suffix'].Index, $match.Groups['suffix'].Length)
}

function Assert-UnchangedCheckout([string] $ExpectedHead, [string] $ExpectedBranch) {
    if ((Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')) -cne $ExpectedHead -or
        (Invoke-ReleaseCommand 'git' @('symbolic-ref', 'HEAD')) -cne $ExpectedBranch -or
        (Invoke-ReleaseCommand 'git' @('status', '--porcelain', '--untracked-files=no'))) {
        throw 'Der Checkout muss auf dem erwarteten Commit stehen und frei von verfolgten lokalen Aenderungen sein.'
    }
}

function Get-CommittedPom([string] $Commit) {
    if ($Commit -cnotmatch '^[0-9a-f]{40,64}$') { throw 'Ungueltige Git-Commit-ID.' }
    $start = New-Object Diagnostics.ProcessStartInfo
    $start.FileName = (Get-Command git -CommandType Application | Select-Object -First 1).Source
    $start.Arguments = "cat-file blob ${Commit}:pom.xml"
    $start.WorkingDirectory = (Get-Location).Path
    $start.UseShellExecute = $false
    $start.RedirectStandardOutput = $true
    $process = [Diagnostics.Process]::Start($start)
    $bytes = New-Object IO.MemoryStream
    try {
        $process.StandardOutput.BaseStream.CopyTo($bytes)
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "Die POM des Commits $Commit konnte nicht gelesen werden." }
        return (New-Object Text.UTF8Encoding($false, $true)).GetString($bytes.ToArray())
    } finally {
        $bytes.Dispose()
        $process.Dispose()
    }
}

function Assert-ReleaseCommit([string] $Base, [string] $Commit, [string] $Version) {
    $changedPaths = @(Invoke-ReleaseCommand 'git' @('diff', '--name-only', $Base, $Commit, '--'))
    if ((Invoke-ReleaseCommand 'git' @('rev-list', '--parents', '-1', $Commit)) -cne "$Commit $Base" -or
        $changedPaths.Count -ne 1 -or $changedPaths[0] -cne 'pom.xml' -or
        (Invoke-ReleaseCommand 'git' @('diff', '--summary', $Base, $Commit, '--', 'pom.xml'))) {
        throw 'Vor dem Release muss der lokale Branch dem GitHub-Standardbranch entsprechen. Erlaubt ist ein einzelner vorbereiteter Release-Commit.'
    }

    if ((ConvertTo-ReleasePom (Get-CommittedPom $Base) $Version) -cne (Get-CommittedPom $Commit)) {
        throw 'Der vorbereitete Release-Commit darf nur die Projektversion aendern.'
    }
}

$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$pomVersion = Get-MduaVersion $root
$version = $pomVersion -creplace '-SNAPSHOT$', ''
if ($version -cnotmatch $MduaVersion) { throw 'Expected MAJOR.MINOR.PATCH[-SNAPSHOT] in the POM.' }
$tag = "v$version"
$snapshot = $pomVersion -cne $version
if (-not $Publish) {
    Write-Output "Vorschau $tag -> $MduaRepository (POM $pomVersion)"
    Write-Output '-Publish pusht zuerst die vorhandenen Commits des Standardbranches.'
    if ($snapshot) { Write-Output "Danach setzt das Skript die POM-Version auf $version und pusht Release-Commit und Tag gemeinsam." }
    return
}

Push-Location -LiteralPath $root
try {
    $gitRoot = Invoke-ReleaseCommand 'git' @('rev-parse', '--show-toplevel')
    if ([IO.Path]::GetFullPath($gitRoot) -ne $root) { throw 'The POM must be at the root of its Git checkout.' }
    $branch = Invoke-ReleaseCommand 'git' @('symbolic-ref', '--short', 'HEAD')
    $head = Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')
    $branchRef = "refs/heads/$branch"
    Assert-UnchangedCheckout $head $branchRef
    $tagRef = "refs/tags/$tag"
    $remotePattern = '^(https://github\.com/|git@github\.com:|ssh://git@github\.com/)' + [regex]::Escape($MduaRepository) + '(\.git)?$'
    foreach ($direction in @(@('--all', 'origin'), @('--push', '--all', 'origin'))) {
        $urls = @(Invoke-ReleaseCommand 'git' (@('remote', 'get-url') + $direction))
        if ($urls.Count -ne 1 -or $urls[0] -notmatch $remotePattern) { throw 'Unexpected GitHub fetch or push URL.' }
    }
    $pushUrl = $urls[0]
    $headLines = @(Invoke-ReleaseCommand 'git' @('ls-remote', '--symref', $pushUrl, 'HEAD'))
    $remoteCommitLine = @($headLines | Where-Object { $_ -cmatch '^[0-9a-f]{40,64}\tHEAD$' })
    if ("ref: $branchRef`tHEAD" -cnotin $headLines -or $remoteCommitLine.Count -ne 1) {
        throw 'Der aktuelle Branch muss der GitHub-Standardbranch sein.'
    }
    $remoteHead = ($remoteCommitLine[0] -split "`t")[0]

    & git show-ref --verify --quiet $tagRef
    $tagStatus = $LASTEXITCODE
    if ($tagStatus -notin @(0, 1)) { throw 'Der lokale Tag konnte nicht geprueft werden.' }
    $localTagCommit = if ($tagStatus -eq 0) { Invoke-ReleaseCommand 'git' @('rev-parse', '--verify', "${tagRef}^{commit}") }

    if (-not $snapshot -and $localTagCommit -ceq $head -and $head -cne $remoteHead) {
        # A retry keeps the prepared release commit and its tag in the same push.
        Assert-ReleaseCommit $remoteHead $head $version
    } else {
        Assert-UnchangedCheckout $head $branchRef
        & git push --no-follow-tags -- $pushUrl "${head}:$branchRef"
        if ($LASTEXITCODE -ne 0) { throw 'Standardbranch-Push fehlgeschlagen. Release abgebrochen.' }
        $remoteHead = $head
    }

    $tagObject = $null
    if ($tagStatus -eq 0) {
        if ($snapshot -or $localTagCommit -cne $head) {
            throw "Der lokale Tag $tag verweist auf einen anderen Release-Stand. Fuer ein neues Release ist eine neue POM-Version erforderlich."
        }
        $tagObject = Invoke-ReleaseCommand 'git' @('rev-parse', '--verify', "${tagRef}^{tag}")
    }
    $remoteTag = Invoke-ReleaseCommand 'git' @('ls-remote', '--tags', $pushUrl, $tagRef)
    if ($remoteTag) {
        if ($tagObject -and $remoteTag -ceq "$tagObject`t$tagRef" -and $head -ceq $remoteHead) {
            Write-Output "Tag $tag ist bereits auf GitHub. Workflow: https://github.com/$MduaRepository/actions"
            return
        }
        throw "Der Tag $tag ist auf GitHub bereits belegt."
    }

    Assert-UnchangedCheckout $head $branchRef
    if ((Get-MduaVersion $root) -cne $pomVersion) { throw 'Die POM-Version wurde waehrend der Release-Pruefung geaendert.' }
    if ($snapshot) {
        $pomFile = Join-Path $root 'pom.xml'
        $utf8 = New-Object Text.UTF8Encoding($false, $true)
        $source = $utf8.GetString([IO.File]::ReadAllBytes($pomFile))
        [IO.File]::WriteAllText($pomFile, (ConvertTo-ReleasePom $source $version), $utf8)
        Invoke-ReleaseCommand 'git' @('commit', '--only', '-m', "Release $version", '--', 'pom.xml')
        $head = Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')
        Assert-ReleaseCommit $remoteHead $head $version
    }

    if (-not $tagObject) {
        Invoke-ReleaseCommand 'git' @('tag', '-a', $tag, $head, '-m', "Maven Dependency Update Analyzer $version")
        $tagObject = Invoke-ReleaseCommand 'git' @('rev-parse', '--verify', "${tagRef}^{tag}")
    }
    $refs = @("${tagRef}:$tagRef")
    if ($head -cne $remoteHead) { $refs += "${head}:$branchRef" }
    & git push --atomic --no-follow-tags -- $pushUrl @refs
    if ($LASTEXITCODE -ne 0) {
        $pushed = @(Invoke-ReleaseCommand 'git' @('ls-remote', $pushUrl, $branchRef, $tagRef))
        if ("$tagObject`t$tagRef" -cnotin $pushed -or "$head`t$branchRef" -cnotin $pushed) {
            throw 'Tag-Push fehlgeschlagen. Release-Commit und Tag bleiben lokal fuer einen erneuten Aufruf erhalten.'
        }
    }
    Write-Output "Tag $tag veroeffentlicht. Workflow: https://github.com/$MduaRepository/actions"
} finally { Pop-Location }

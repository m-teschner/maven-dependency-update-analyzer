[CmdletBinding()]
param([switch] $Publish)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-common.ps1')

function Get-PomVersionSpan([string] $Content) {
    if ($PSVersionTable.PSEdition -eq 'Desktop') { Add-Type -AssemblyName 'System.Xml.Linq' }
    $start = if ($Content.StartsWith([string][char]0xFEFF, [StringComparison]::Ordinal)) { 1 } else { 0 }
    $source = $Content.Substring($start)
    $xml = [Xml.Linq.XDocument]::Parse($source, [Xml.Linq.LoadOptions]::SetLineInfo)
    $element = $xml.Root.Element([Xml.Linq.XName]::Get('version', $xml.Root.Name.NamespaceName))
    if ($null -eq $element) { throw 'Die Projektversion fehlt in der POM.' }
    $currentVersion = $element.Value.Trim()
    $line = [Xml.IXmlLineInfo].GetProperty('LineNumber').GetValue($element, $null)
    $column = [Xml.IXmlLineInfo].GetProperty('LinePosition').GetValue($element, $null)
    $lineStart = 0
    if ($line -gt 1) {
        $newline = [regex]::Matches($source, '\r\n|\r|\n')[$line - 2]
        $lineStart = $newline.Index + $newline.Length
    }
    $offset = $lineStart + $column - 1
    $pattern = '\A<?version\s*>\s*(?<version>' + [regex]::Escape($currentVersion) + ')(?=\s*</version>)'
    $match = [regex]::Match($source.Substring($offset), $pattern)
    if (-not $match.Success) { throw 'Die Projektversion kann im XML-Quelltext nicht eindeutig ersetzt werden.' }
    $versionGroup = $match.Groups['version']
    return [pscustomobject]@{ Value = $currentVersion; Offset = $start + $offset + $versionGroup.Index; Length = $versionGroup.Length }
}

function Get-PomWithoutVersion([string] $Content) {
    $span = Get-PomVersionSpan $Content
    return $Content.Remove($span.Offset, $span.Length).Replace("`r`n", "`n")
}

function Get-GitPom([string] $Spec) {
    $blob = Invoke-ReleaseCommand 'git' @('rev-parse', '--verify', $Spec)
    if ($blob -cnotmatch '^[0-9a-f]{40,64}$') { throw 'Ungueltige Git-Objekt-ID fuer die POM.' }
    $start = New-Object Diagnostics.ProcessStartInfo
    $start.FileName = (Get-Command git -CommandType Application | Select-Object -First 1).Source
    $start.Arguments = "cat-file blob $blob"
    $start.WorkingDirectory = (Get-Location).Path
    $start.UseShellExecute = $false
    $start.RedirectStandardOutput = $true
    $process = [Diagnostics.Process]::Start($start)
    $bytes = New-Object IO.MemoryStream
    try {
        $process.StandardOutput.BaseStream.CopyTo($bytes)
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "Die POM unter $Spec konnte nicht gelesen werden." }
        return (New-Object Text.UTF8Encoding($false, $true)).GetString($bytes.ToArray())
    } finally {
        $bytes.Dispose()
        $process.Dispose()
    }
}

function Assert-PublishableCheckout([string] $Head, [string] $BranchRef, [string] $PomFile, [string] $Source) {
    if ((Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')) -cne $Head -or
        (Invoke-ReleaseCommand 'git' @('symbolic-ref', 'HEAD')) -cne $BranchRef -or
        (New-Object Text.UTF8Encoding($false, $true)).GetString([IO.File]::ReadAllBytes($PomFile)) -cne $Source) {
        throw 'Branch, HEAD oder POM wurde waehrend der Release-Pruefung geaendert.'
    }

    $status = @(Invoke-ReleaseCommand 'git' @('status', '--porcelain=v1', '--untracked-files=all'))
    if ($status.Count -eq 0) { return }
    if ($status.Count -ne 1 -or $status[0] -cnotmatch '^(?: M|M |MM) pom\.xml$') {
        throw 'Vor dem Release ist als einzige uncommittete Aenderung die Projektversion in pom.xml zulaessig.'
    }

    $layout = Get-PomWithoutVersion (Get-GitPom 'HEAD:pom.xml')
    if ((Get-PomWithoutVersion (Get-GitPom ':pom.xml')) -cne $layout -or
        (Get-PomWithoutVersion $Source) -cne $layout -or
        (Invoke-ReleaseCommand 'git' @('diff', '--summary', 'HEAD', '--', 'pom.xml')) -or
        (Invoke-ReleaseCommand 'git' @('diff', '--cached', '--summary', 'HEAD', '--', 'pom.xml'))) {
        throw 'In pom.xml darf sich fuer den Release nur die Projektversion aendern.'
    }
}

function Assert-ReleaseCommit([string] $Base, [string] $Commit, [string] $ReleaseContent) {
    $changedPaths = @(Invoke-ReleaseCommand 'git' @('diff', '--name-only', $Base, $Commit, '--'))
    if ((Invoke-ReleaseCommand 'git' @('rev-list', '--parents', '-1', $Commit)) -cne "$Commit $Base" -or
        $changedPaths.Count -ne 1 -or $changedPaths[0] -cne 'pom.xml' -or
        (Invoke-ReleaseCommand 'git' @('diff', '--summary', $Base, $Commit, '--', 'pom.xml')) -or
        (Get-GitPom "${Commit}:pom.xml").Replace("`r`n", "`n") -cne $ReleaseContent.Replace("`r`n", "`n")) {
        throw 'Der Release-Commit muss genau die vorbereitete Aenderung der Projektversion enthalten.'
    }
}

$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$pomVersion = Get-MduaVersion $root
$version = $pomVersion -creplace '-SNAPSHOT$', ''
if ($version -cnotmatch $MduaVersion -or $pomVersion -ceq $version) {
    throw 'Die Projektversion in pom.xml muss dem Format MAJOR.MINOR.PATCH-SNAPSHOT entsprechen.'
}
$parts = $version.Split('.')
$nextPatch = [int] $parts[2] + 1
$nextVersion = "$($parts[0]).$($parts[1]).$nextPatch"
if ($nextVersion -cnotmatch $MduaVersion) { throw 'Die naechste Patch-Version liegt ausserhalb des Versionsformats.' }
$nextSnapshot = "$nextVersion-SNAPSHOT"
$tag = "v$version"

Push-Location -LiteralPath $root
try {
    $gitRoot = Invoke-ReleaseCommand 'git' @('rev-parse', '--show-toplevel')
    if ([IO.Path]::GetFullPath($gitRoot) -ne $root) { throw 'The POM must be at the root of its Git checkout.' }
    if (-not $Publish) {
        Write-Output "Vorschau $pomVersion -> $version, Tag $tag, danach lokal $nextSnapshot."
        Write-Output "Mit -Publish werden Standardbranch und Tag gemeinsam an $MduaRepository gepusht."
        return
    }

    $pomFile = Join-Path $root 'pom.xml'
    $utf8 = New-Object Text.UTF8Encoding($false, $true)
    $source = $utf8.GetString([IO.File]::ReadAllBytes($pomFile))
    $span = Get-PomVersionSpan $source
    if ($span.Value -cne $pomVersion) { throw 'Die POM-Version wurde waehrend der Release-Pruefung geaendert.' }
    $prefix = $source.Substring(0, $span.Offset)
    $suffix = $source.Substring($span.Offset + $span.Length)
    $releaseContent = $prefix + $version + $suffix
    $nextContent = $prefix + $nextSnapshot + $suffix

    $branch = Invoke-ReleaseCommand 'git' @('symbolic-ref', '--short', 'HEAD')
    $head = Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')
    $branchRef = "refs/heads/$branch"
    Assert-PublishableCheckout $head $branchRef $pomFile $source
    $trackingRemote = Invoke-ReleaseCommand 'git' @('config', '--get', "branch.$branch.remote")
    $merge = Invoke-ReleaseCommand 'git' @('config', '--get', "branch.$branch.merge")
    if (-not $trackingRemote -or $trackingRemote -eq '.' -or $merge -cne $branchRef) {
        throw 'Der lokale Branch muss einen gleichnamigen Branch auf GitHub verfolgen.'
    }
    $tagRef = "refs/tags/$tag"
    $remotePattern = '^(https://github\.com/|git@github\.com:|ssh://git@github\.com/)' + [regex]::Escape($MduaRepository) + '(\.git)?$'
    foreach ($direction in @(@('--all'), @('--push', '--all'))) {
        $urls = @(Invoke-ReleaseCommand 'git' (@('remote', 'get-url') + $direction + @('--', $trackingRemote)))
        if ($urls.Count -ne 1 -or $urls[0] -notmatch $remotePattern) { throw 'Unexpected GitHub fetch or push URL.' }
    }
    $pushUrl = $urls[0]
    & git show-ref --verify --quiet $tagRef
    if ($LASTEXITCODE -ne 1) { throw "Der lokale Tag $tag existiert bereits oder konnte nicht geprueft werden." }
    $headLines = @(Invoke-ReleaseCommand 'git' @('ls-remote', '--symref', $pushUrl, 'HEAD', $tagRef))
    $remoteCommitLine = @($headLines | Where-Object { $_ -cmatch '^[0-9a-f]{40,64}\tHEAD$' })
    if ("ref: $branchRef`tHEAD" -cnotin $headLines -or $remoteCommitLine.Count -ne 1) {
        throw 'Der aktuelle Branch muss der GitHub-Standardbranch sein.'
    }
    $remoteHead = ($remoteCommitLine[0] -split "`t")[0]
    if ($headLines | Where-Object { $_.EndsWith("`t$tagRef", [StringComparison]::Ordinal) }) {
        throw "Der Tag $tag ist auf GitHub bereits belegt."
    }
    & git merge-base --is-ancestor $remoteHead $head
    if ($LASTEXITCODE -ne 0) {
        throw 'Der lokale Branch muss den aktuellen GitHub-Stand enthalten. Bitte zuerst den Stand integrieren.'
    }

    Assert-PublishableCheckout $head $branchRef $pomFile $source
    [IO.File]::WriteAllText($pomFile, $releaseContent, $utf8)
    Invoke-ReleaseCommand 'git' @('commit', '--only', '-m', "Version $version veroeffentlichen", '--', 'pom.xml')
    $releaseHead = Invoke-ReleaseCommand 'git' @('rev-parse', 'HEAD')
    Assert-ReleaseCommit $head $releaseHead $releaseContent
    Invoke-ReleaseCommand 'git' @('tag', '-a', $tag, $releaseHead, '-m', "Maven Dependency Update Analyzer $version")
    & git push --atomic --no-follow-tags -- $pushUrl "${releaseHead}:$branchRef" "${tagRef}:$tagRef"
    if ($LASTEXITCODE -ne 0) {
        throw 'Release-Push fehlgeschlagen. Commit und Tag bleiben lokal. Vor einem weiteren Versuch den GitHub-Stand pruefen.'
    }
    try {
        Assert-PublishableCheckout $releaseHead $branchRef $pomFile $releaseContent
        [IO.File]::WriteAllText($pomFile, $nextContent, $utf8)
    } catch { throw "Tag $tag wurde gepusht. $nextSnapshot konnte lokal nicht vorbereitet werden. $($_.Exception.Message)" }
    Write-Output "Branch und Tag $tag atomar gepusht. $nextSnapshot wurde lokal und uncommittet vorbereitet."
    Write-Output "Workflow: https://github.com/$MduaRepository/actions"
} finally { Pop-Location }

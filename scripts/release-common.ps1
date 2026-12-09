$MduaRepository = 'm-teschner/maven-dependency-update-analyzer'
$MduaVersion = '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$'

function Invoke-ReleaseCommand([string] $File, [string[]] $Arguments) {
    $result = & $File @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Command failed with exit code ${LASTEXITCODE}: $File $($Arguments[0])" }
    return $result
}

function Get-MduaVersion([string] $Root) {
    [xml] $pom = Get-Content -LiteralPath (Join-Path $Root 'pom.xml') -Raw
    if ($pom.project.groupId -cne 'de.mdua' -or $pom.project.artifactId -cne 'maven-dependency-update-analyzer') {
        throw 'Unexpected POM product identity.'
    }
    return [string] $pom.project.version
}

function Get-MduaReleaseFiles([string] $Directory, [string] $Platform, [string] $Version) {
    $expected = @("mdua-$Version-app.zip", "mdua-deps-$Platform.zip", "mdua-setup-$Platform.zip")
    $checksums = @{}
    foreach ($line in (Get-Content -LiteralPath (Join-Path $Directory 'SHA256SUMS'))) {
        if ($line -cnotmatch '^([0-9a-f]{64})  (mdua-[a-z0-9.-]+\.zip)$' -or
            $Matches[2] -cnotin $expected -or $checksums.ContainsKey($Matches[2])) {
            throw 'Invalid release checksum list.'
        }
        $checksums[$Matches[2]] = $Matches[1]
    }
    if ($checksums.Count -ne $expected.Count -or @(Get-ChildItem -LiteralPath $Directory -Filter '*.zip' -File).Count -ne $expected.Count) {
        throw "Unexpected archive set for $Platform."
    }
    foreach ($name in $expected) {
        $file = Get-Item -LiteralPath (Join-Path $Directory $name)
        $digest = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($file.Length -le 0 -or $file.Length -gt 512MB -or $digest -cne $checksums[$name]) {
            throw "Release checksum or archive size mismatch: $name"
        }
        [pscustomobject]@{ Name = $name; Path = $file.FullName; Digest = "sha256:$digest"; Size = $file.Length }
    }
}

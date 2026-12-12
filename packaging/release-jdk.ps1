function Get-ReleaseJlink([string] $JavaHome, [string] $ExpectedVersion, [string] $JlinkName) {
    if ($ExpectedVersion -cnotmatch '^25\.\d+\.\d+(?:\.\d+)?\+\d+$') {
        throw "Expected an exact Java 25 release and build number in .java-version, found '$ExpectedVersion'."
    }
    if (-not [IO.Path]::IsPathFullyQualified($JavaHome)) {
        throw "JAVA_HOME must point to a Temurin $ExpectedVersion x64 JDK. Found '$JavaHome'."
    }

    $releaseFile = Join-Path $JavaHome 'release'
    if (-not (Test-Path -LiteralPath $releaseFile -PathType Leaf)) {
        throw "JAVA_HOME '$JavaHome' has no JDK release file. Expected Temurin $ExpectedVersion x64."
    }
    $release = Get-Content -LiteralPath $releaseFile -Raw
    $metadata = @{}
    foreach ($field in [regex]::Matches($release, '(?m)^(JAVA_VERSION|JAVA_RUNTIME_VERSION|IMPLEMENTOR|OS_ARCH)="([^"\r\n]*)"\r?$')) {
        $metadata[$field.Groups[1].Value] = $field.Groups[2].Value
    }

    $expectedJavaVersion = ($ExpectedVersion -split '\+', 2)[0]
    $runtimeVersion = $metadata.JAVA_RUNTIME_VERSION -creplace '-LTS$', ''
    if ($metadata.JAVA_VERSION -cne $expectedJavaVersion -or $runtimeVersion -cne $ExpectedVersion -or
        $metadata.IMPLEMENTOR -cne 'Eclipse Adoptium' -or $metadata.OS_ARCH -cnotin @('amd64', 'x86_64')) {
        throw "Expected Temurin $ExpectedVersion x64 in JAVA_HOME '$JavaHome'. Found JAVA_VERSION='$($metadata.JAVA_VERSION)', JAVA_RUNTIME_VERSION='$($metadata.JAVA_RUNTIME_VERSION)', IMPLEMENTOR='$($metadata.IMPLEMENTOR)', OS_ARCH='$($metadata.OS_ARCH)'."
    }

    $jlink = Join-Path $JavaHome "bin/$JlinkName"
    if (-not (Test-Path -LiteralPath $jlink -PathType Leaf)) {
        throw "JAVA_HOME '$JavaHome' has no '$JlinkName' tool. Expected a Temurin $ExpectedVersion x64 JDK."
    }
    Write-Host "Using Temurin $($metadata.JAVA_RUNTIME_VERSION) ($($metadata.OS_ARCH)) from JAVA_HOME '$JavaHome'."
    return $jlink
}

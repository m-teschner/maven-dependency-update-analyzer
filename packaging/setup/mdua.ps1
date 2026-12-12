[CmdletBinding()]
param(
    [Parameter(Position = 0)] [ValidateSet('install', 'launch', 'check', 'prepare', 'smoke')] [string] $Action = 'install',
    [string] $Root = (Join-Path $env:LOCALAPPDATA 'MavenDependencyUpdateAnalyzer'),
    [string] $Version,
    [string] $App,
    [string] $Deps,
    [Alias('no-shortcut')] [switch] $NoShortcut
)

$ErrorActionPreference = 'Stop'
if ($env:PROCESSOR_ARCHITECTURE -ne 'AMD64') { throw 'Dieses Setup benoetigt Windows x64.' }
$Root = [IO.Path]::GetFullPath($Root)
$pythonVersion = '3.14.11'
$pythonDigest = '52b9775fe08eb7344068fb2ea161482cd78fdccbbe921603271cd60aaaec5964'
$cache = Join-Path $Root 'bootstrap-runtime'
$runtime = Join-Path $cache "python-$pythonVersion"
$python = Join-Path $runtime 'python.exe'

if (!(Test-Path -LiteralPath $python -PathType Leaf)) {
    [void] [IO.Directory]::CreateDirectory($cache)
    $staging = Join-Path $cache ('.python-' + [guid]::NewGuid().ToString('N'))
    [void] [IO.Directory]::CreateDirectory($staging)
    try {
        $archive = Join-Path $staging 'python.zip'
        $source = "https://www.python.org/ftp/python/$pythonVersion/python-$pythonVersion-embed-amd64.zip"
        $ProgressPreference = 'SilentlyContinue'
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        Invoke-WebRequest -UseBasicParsing -Uri $source -OutFile $archive -TimeoutSec 120
        if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -cne $pythonDigest) {
            throw 'Die SHA-256-Pruefsumme der Python-Laufzeit stimmt nicht.'
        }
        $unpacked = Join-Path $staging 'runtime'
        Expand-Archive -LiteralPath $archive -DestinationPath $unpacked
        try { [IO.Directory]::Move($unpacked, $runtime) } catch {
            if (!(Test-Path -LiteralPath $python -PathType Leaf)) { throw }
        }
    } finally {
        [IO.Directory]::Delete($staging, $true)
    }
}

$arguments = @($Action, '-root', $Root)
if ($Version) { $arguments += @('-version', $Version) }
if ($App) { $arguments += @('-app', $App) }
if ($Deps) { $arguments += @('-deps', $Deps) }
if ($NoShortcut) { $arguments += '-no-shortcut' }
& $python -I -B (Join-Path $PSScriptRoot 'bootstrap.py') @arguments
exit $LASTEXITCODE

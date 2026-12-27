$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$dir = Join-Path $project 'build/android-deps'
$jar = Join-Path $dir 'zxing-core-3.5.4.jar'
$digest = '71de5d89341b5fcf5dd89da7f44e84d825d0e084cdf3ec77c9abe26b0f0ceb13'
function Test-QrDigest([string]$file) {
    $inputStream = [IO.File]::OpenRead($file)
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash($inputStream)).Replace('-', '') -eq $digest) }
    finally { $sha.Dispose(); $inputStream.Dispose() }
}
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$temporary = Join-Path $dir ([Guid]::NewGuid().ToString() + '.jar')
try {
    if (-not (Test-Path -LiteralPath $jar) -or -not (Test-QrDigest $jar)) {
        $uri = 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.4/core-3.5.4.jar'
        Invoke-WebRequest -UseBasicParsing -Uri $uri -OutFile $temporary -TimeoutSec 45
        if (-not (Test-QrDigest $temporary)) {
            throw 'ZXing dependency failed SHA-256 verification.'
        }
        Move-Item -LiteralPath $temporary -Destination $jar -Force
    }

    # Match app/build.gradle.kts. MultiFormat dispatchers reference the other barcode packages.
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    Copy-Item -LiteralPath $jar -Destination $temporary
    $archive = [IO.Compression.ZipFile]::Open($temporary, 'Update')
    try {
        foreach ($entry in @($archive.Entries)) {
            if ($entry.FullName -cnotmatch '^com/google/zxing/(?!MultiFormat)(?:(?:common|qrcode)/.+|[^/]+)\.class$') {
                $entry.Delete()
            }
        }
    } finally { $archive.Dispose() }
    $qrJar = Join-Path $dir 'zxing-qr-3.5.4.jar'
    Move-Item -LiteralPath $temporary -Destination $qrJar -Force
    Write-Output $qrJar
} finally {
    if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
}

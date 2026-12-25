<#
.SYNOPSIS
    Builds release files for both apps into dist\ and writes SHA256SUMS.txt.
.PARAMETER CertificateThumbprint
    Optional. Signs the host with this code-signing certificate from your certificate store.
    Without it the host is unsigned and Windows SmartScreen will warn about it.
#>
param(
    [string]$CertificateThumbprint,
    [string]$TimestampUrl = 'http://timestamp.digicert.com'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot

function Get-Version([string]$File, [string]$Pattern) {
    $match = [regex]::Match([IO.File]::ReadAllText((Join-Path $root $File)), $Pattern)
    if (-not $match.Success) { throw "No version found in $File" }
    $match.Groups[1].Value
}
$version = Get-Version 'windows-host\Cargo.toml' '(?m)^version = "([^"]+)"'
$phone = Get-Version 'app\build.gradle.kts' 'versionName = "([^"]+)"'
if ($version -ne $phone) { throw "Versions differ: host $version, phone $phone" }
if (-not [IO.File]::ReadAllText((Join-Path $root 'CHANGELOG.md')).Contains("## $version")) {
    throw "CHANGELOG.md has no entry for $version"
}

$dist = Join-Path $root "dist\$version"
if (Test-Path -LiteralPath $dist) { throw "$dist already exists; remove it first" }

Push-Location (Join-Path $root 'windows-host')
try {
    cargo build --release --locked
    if ($LASTEXITCODE -ne 0) { throw 'Host build failed' }
    $target = (cargo metadata --format-version 1 --no-deps --locked | ConvertFrom-Json).target_directory
} finally { Pop-Location }
Push-Location $root
try {
    .\gradlew.bat :app:assembleRelease --console=plain -q
    if ($LASTEXITCODE -ne 0) { throw 'Android build failed' }
} finally { Pop-Location }

New-Item -ItemType Directory -Path $dist | Out-Null
$exe = Join-Path $dist 'lanclip-host.exe'
Copy-Item -LiteralPath (Join-Path $target 'release\lanclip-host.exe') -Destination $exe
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'install.ps1') -Destination $dist

$apk = Get-ChildItem (Join-Path $root 'app\build\outputs\apk\release') -Filter *.apk | Select-Object -First 1
if ($apk.Name -like '*unsigned*') { Write-Warning 'The APK is unsigned: keystore.properties is missing.' }
Copy-Item -LiteralPath $apk.FullName -Destination (Join-Path $dist "lanclip-$version$(if ($apk.Name -like '*unsigned*') { '-unsigned' }).apk")

if ($CertificateThumbprint) {
    signtool sign /sha1 $CertificateThumbprint /fd SHA256 /td SHA256 /tr $TimestampUrl $exe
    if ($LASTEXITCODE -ne 0) { throw 'Signing failed' }
} else {
    Write-Warning 'The host is unsigned: no -CertificateThumbprint was given.'
}

$sums = Get-ChildItem -LiteralPath $dist -File | Sort-Object Name | ForEach-Object {
    '{0}  {1}' -f (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $_.Name
}
[IO.File]::WriteAllText((Join-Path $dist 'SHA256SUMS.txt'), ($sums -join "`n") + "`n")
Write-Output "Release files are in $dist"

# @FilePath: scripts/prepare_android_release.ps1
# @Author: Exeland (K. V. Nikitin)
# @Copyright: Copyright (c) 2026 Exeland (K. V. Nikitin). All rights reserved.
param(
    [Parameter(Mandatory)][string]$FirmwareDirectory,
    [Parameter(Mandatory)][string]$Keystore,
    [Parameter(Mandatory)][string]$KeyAlias,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-fA-F]{64}$')][string]$CertificateSha256,
    [Parameter(Mandatory)][string]$BuildToolsDirectory
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$firmware = (Resolve-Path -LiteralPath $FirmwareDirectory).Path
$key = (Resolve-Path -LiteralPath $Keystore).Path
$tools = (Resolve-Path -LiteralPath $BuildToolsDirectory).Path
$rootPrefix = $root.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
if ($key.StartsWith($rootPrefix, [StringComparison]::OrdinalIgnoreCase)) { throw 'Keep the keystore outside the repository.' }
if (!$env:APP_RELEASE_STORE_PASS -or !$env:APP_RELEASE_KEY_PASS) { throw 'Set the signing password environment variables in this process.' }
$signer = Join-Path $tools 'apksigner.bat'
$aapt = Join-Path $tools 'aapt.exe'
function Run([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "Command failed: $([IO.Path]::GetFileName($exe)) ($LASTEXITCODE)" }
}
function Sha([string]$file) { (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant() }
function Git([string[]]$arguments) { Run git.exe (@('-c', "safe.directory=$($root.Replace('\','/'))", '-C', $root) + $arguments) }
function AssertClean {
    if (Git @('status', '--porcelain', '--untracked-files=normal')) { throw 'Release requires a clean source checkout and index.' }
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
Push-Location $root
try {
    AssertClean
    $revision = Git @('rev-parse', 'HEAD')
    $approvedCertificate = (Get-Content -Raw 'release/signing-certificate.sha256').Trim()
    if ($CertificateSha256 -ne $approvedCertificate) { throw 'Signing certificate differs from the release pin.' }
    $pin = Get-Content -Raw 'release/firmware.lock.json' | ConvertFrom-Json
    $zipPath = Join-Path $firmware 'McLighting-ESP8266-USB.zip'
    $otaPath = Join-Path $firmware 'McLighting-ESP8266-OTA.bin'
    if ((Sha $zipPath) -ne $pin.usb_sha256 -or (Sha $otaPath) -ne $pin.image_sha256) {
        throw 'FW-RELEASE artifacts do not match the tracked lock.'
    }
    $job = Join-Path $root ('build/releases/work-' + [guid]::NewGuid().ToString('N'))
    $assets = Join-Path $job 'assets'
    $bundle = Join-Path $assets 'firmware/esp8266'
    New-Item -ItemType Directory -Path $bundle -Force | Out-Null
    $zip = [IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
        $names = @{}
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName -cnotmatch '^(manifest\.json|[A-Za-z0-9_][A-Za-z0-9_.-]*\.bin)$' -or
                $names.ContainsKey($entry.FullName) -or $entry.Length -gt 4194304) { throw 'Invalid USB ZIP entry.' }
            $names[$entry.FullName] = $true
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $bundle $entry.FullName))
        }
    } finally { $zip.Dispose() }
    $manifestPath = Join-Path $bundle 'manifest.json'
    if ((Sha $manifestPath) -ne $pin.manifest_sha256) { throw 'Firmware manifest does not match the tracked lock.' }
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    if ($manifest.firmware_version -ne $pin.version -or $manifest.git_revision -ne $pin.git_revision -or
        $manifest.channel -ne 'prerelease' -or $manifest.dirty -cne $false -or
        (Sha (Join-Path $bundle 'McLighting.bin')) -ne $pin.image_sha256) { throw 'Firmware does not match the tagged RC.' }
    Get-ChildItem 'app/src/main/assets' -Force | Where-Object Name -ne 'firmware' | Copy-Item -Destination $assets -Recurse
    $buildOutput = Join-Path $job 'app-build'
    Run '.\gradlew.bat' @(':app:assembleRelease', ':app:testDebugUnitTest', '--tests', 'com.example.mclightingapp.EmbeddedFirmwareTest', "-PreleaseAssets=$assets", "-PreleaseOutput=$buildOutput")
    AssertClean
    if ((Git @('rev-parse','HEAD')) -ne $revision) { throw 'HEAD changed during the release build.' }
    $apkFolder = Join-Path $buildOutput 'outputs/apk/release'
    $listing = Get-Content "$apkFolder/output-metadata.json" -Raw | ConvertFrom-Json
    if ($listing.variantName -ne 'release' -or $listing.applicationId -ne 'com.example.mclightingapp' -or
        $listing.elements.Count -ne 1) { throw 'Unexpected release APK metadata.' }
    $element = $listing.elements[0]
    $unsigned = Join-Path $apkFolder $element.outputFile
    $apk = Join-Path $job 'McLightingApp.apk'
    Run $signer @('sign','--ks',$key,'--ks-key-alias',$KeyAlias,'--ks-pass','env:APP_RELEASE_STORE_PASS',
        '--key-pass','env:APP_RELEASE_KEY_PASS','--out',$apk,$unsigned)
    $signature = (Run $signer @('verify','--print-certs',$apk)) -join "`n"
    $certificates = [regex]::Matches($signature, '(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})\s*$')
    if ($certificates.Count -ne 1 -or $certificates[0].Groups[1].Value -ne $CertificateSha256 -or
        $signature -match '(?im)^Signer #\d+ certificate DN: .*CN=Android Debug(?:,|$)') { throw 'APK must use the approved non-debug signing certificate.' }
    $archive = [IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $bins = @($archive.Entries | Where-Object { $_.FullName -like 'assets/firmware/*.bin' })
        $primary = @($bins | Where-Object { $_.FullName -ceq 'assets/firmware/esp8266/McLighting.bin' })
        if ($primary.Count -ne 1 -or $bins.Count -ne @($manifest.images).Count) { throw 'Unexpected APK firmware layout.' }
        $expectedEntries = @{ 'McLighting.bin' = $pin.image_sha256; 'manifest.json' = $pin.manifest_sha256 }
        foreach ($image in $manifest.images) { $expectedEntries[$image.file] = $image.sha256 }
        foreach ($name in $expectedEntries.Keys) {
            $entry = $archive.GetEntry("assets/firmware/esp8266/$name")
            if (!$entry) { throw "Missing APK firmware entry: $name" }
            $stream = $entry.Open()
            try {
                if ((Get-FileHash -InputStream $stream -Algorithm SHA256).Hash -ne $expectedEntries[$name]) {
                    throw "APK firmware digest mismatch: $name"
                }
            } finally { $stream.Dispose() }
        }
    } finally { $archive.Dispose() }
    $badging = (Run $aapt @('dump','badging',$apk)) -join "`n"
    if ($badging -match '(?m)^application-debuggable' -or $badging -notmatch "(?m)^sdkVersion:'(\d+)'\s*$") {
        throw 'Expected a non-debuggable APK with a declared minimum SDK.'
    }
    $minSdk = [int]$Matches[1]
    $hash = Sha $apk
    $metadata = [ordered]@{
        versionName = $element.versionName; versionCode = $element.versionCode; gitRevision = $revision
        firmwareVersion = $pin.version; firmwareTag = $pin.tag; firmwareGitRevision = $pin.git_revision; firmwareUsbSha256 = $pin.usb_sha256; firmwareManifestSha256 = $pin.manifest_sha256; firmwareSha256 = $pin.image_sha256
        apkSha256 = $hash; apkBytes = (Get-Item $apk).Length; certificateSha256 = $CertificateSha256.ToLowerInvariant()
        atagVersion = 3; minSdk = $minSdk
    }
    $destination = Join-Path $root "build/releases/android-v$($element.versionName)-$($revision.Substring(0,12))"
    New-Item -ItemType Directory -Path $destination | Out-Null
    Copy-Item -LiteralPath $apk -Destination $destination
    Set-Content -Encoding Ascii (Join-Path $destination 'SHA256SUMS.txt') "$hash  McLightingApp.apk"
    $metadata | ConvertTo-Json | Set-Content -Encoding Ascii (Join-Path $destination 'release-metadata.json')
    Write-Output $destination
} finally { Pop-Location }

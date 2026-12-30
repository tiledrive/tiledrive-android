<#
.SYNOPSIS
Builds signed release artifacts into tiledrive\build\staging for review.
Nothing is uploaded, tagged, or published.
#>
param(
    [string]$KeyFile = "$env:USERPROFILE\secure\tiledrive-central-signing-key.asc"
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$staging = Join-Path $root "tiledrive\build\staging"
if (-not (Test-Path $KeyFile)) { throw "Signing key not found: $KeyFile" }

$secure = Read-Host -AsSecureString "Signing key passphrase"
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
Push-Location $root
try {
    $env:SIGNING_KEY = Get-Content -Raw $KeyFile
    $env:SIGNING_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    if (Test-Path $staging) { Remove-Item -Recurse -Force $staging }
    & .\gradlew.bat --no-daemon --no-configuration-cache -PrequireSigning `
        :tiledrive:testReleaseUnitTest :tiledrive:publishReleasePublicationToStagingRepository
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    Remove-Item Env:SIGNING_KEY, Env:SIGNING_PASSWORD -ErrorAction SilentlyContinue
    Pop-Location
}

$artifacts = Get-ChildItem $staging -Recurse -File |
    Where-Object { $_.Name -like "tiledrive-android-*" -and $_.Extension -in ".aar", ".jar", ".pom", ".module" }
if ($artifacts.Count -lt 5) { throw "Expected at least 5 artifacts in $staging" }
foreach ($artifact in $artifacts) {
    if (-not (Test-Path "$($artifact.FullName).asc")) { throw "Missing signature for $($artifact.Name)" }
    Write-Output "Signed $($artifact.Name)"
}
Write-Output "Staged in $staging"

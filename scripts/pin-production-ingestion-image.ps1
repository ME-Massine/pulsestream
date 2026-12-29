# Pins the production ingestion overlay to the image a release promoted, then
# checks the whole manifest set against that release.
#
# The committed overlay names a reserved registry on purpose, so each deployment
# checkout has to choose a release. Copying the digest by hand can leave
# ingestion on a different release than the processor and query services, so this
# reads it from the release lock instead.
#
#   pwsh -File scripts/pin-production-ingestion-image.ps1 -ReleaseVersion v0.7.0
#
# See docs/architecture/release-and-promotion.md.
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $ReleaseVersion,
    [string] $ManifestRoot,
    [string] $RegistryPrefix = "ghcr.io/me-massine/pulsestream"
)

$ErrorActionPreference = "Stop"

# PowerShell 5.1 evaluates default parameter expressions before $PSScriptRoot
# is populated. Resolve the repository-relative default after binding instead.
if ([string]::IsNullOrWhiteSpace($ManifestRoot)) {
    $ManifestRoot = Join-Path $PSScriptRoot "..\infrastructure\kubernetes"
}

Import-Module (Join-Path $PSScriptRoot "lib\PulseStreamRelease.psm1") -Force

$root = (Resolve-Path -LiteralPath $ManifestRoot).Path
$lockPath = Join-Path $root "releases\$ReleaseVersion\images.lock.json"
if (-not (Test-Path -LiteralPath $lockPath -PathType Leaf)) {
    throw "Release '$ReleaseVersion' has no lock at '$lockPath'."
}

$lock = Get-Content -LiteralPath $lockPath -Raw | ConvertFrom-Json
$locked = $lock.images.'ingestion-service'
if ($null -eq $locked -or [string]::IsNullOrWhiteSpace($locked.reference)) {
    throw "Release '$ReleaseVersion' records no ingestion-service image."
}

$overlay = Join-Path $root "overlays\ingestion-production"
$current = (Get-ProductionIngestionImage -OverlayPath $overlay).Image
$repository = if ($current.Registry) { "$($current.Registry)/$($current.Repository)" } else { $current.Repository }

Set-ManifestImageReference `
    -Path (Join-Path $overlay "Kustomization") `
    -Repository $repository `
    -NewReference $locked.reference | Out-Null
Write-Host "Pinned production ingestion to $($locked.reference)"

& (Join-Path $PSScriptRoot "validate-release-manifests.ps1") `
    -ManifestRoot $root `
    -RegistryPrefix $RegistryPrefix `
    -ReleaseVersion $ReleaseVersion `
    -RequireProductionImage

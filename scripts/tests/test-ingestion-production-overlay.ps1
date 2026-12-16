# The production overlay must select a reserved registry before site configuration.
[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
Import-Module (Join-Path $PSScriptRoot "../lib/PulseStreamYaml.psm1") -Force
$root = Join-Path $PSScriptRoot "../../infrastructure/kubernetes"
$base = ConvertFrom-KubernetesYaml -Path (Join-Path $root "ingestion-service/deployment.yaml")
$baseImage = ($base.spec.template.spec.containers | Where-Object name -EQ 'ingestion-service').image

foreach ($environment in @('production', 'development')) {
    $rendered = kubectl kustomize (Join-Path $root "overlays/ingestion-$environment")
    if ($LASTEXITCODE -ne 0) { throw "Could not render the $environment ingestion overlay" }

    $deployments = @(($rendered -join [char]10) -split '(?m)^---\s*$' | Where-Object { $_ -match '(?m)^kind: Deployment$' })
    if ($deployments.Count -ne 1) { throw "Expected one Deployment in the $environment ingestion overlay" }
    $deployment = ConvertFrom-KubernetesYaml -Text $deployments[0]
    $image = ($deployment.spec.template.spec.containers | Where-Object name -EQ 'ingestion-service').image

    if ($environment -eq 'production' -and ($image -eq $baseImage -or $image -notmatch '^deployment-required\.invalid/')) {
        throw "Unconfigured production must use the reserved registry instead of inheriting the base image"
    }
    if ($environment -eq 'development' -and $image -ne $baseImage) {
        throw "The development ingestion overlay must keep the base image"
    }
    Write-Host "[ok] $environment ingestion renders the expected image"
}

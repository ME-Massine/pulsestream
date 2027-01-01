# Checks every directory the documentation tells an operator to apply as a whole.
#
# `kubectl apply -f <directory>/` applies each manifest in it. An example Secret
# there replaces the live credentials with placeholders, and a NodePort there
# exposes a service that the operator did not ask to expose.
[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$kubernetesRoot = Join-Path $repoRoot "infrastructure/kubernetes"

function Assert-True {
    param([Parameter(Mandatory)] [string] $What, [Parameter(Mandatory)] [bool] $Condition)
    if (-not $Condition) { throw $What }
    Write-Host "[ok] $What"
}

# The files `kubectl apply -f <directory>` reads: these extensions, not recursive.
function Get-AppliedManifest {
    param([Parameter(Mandatory)] [string] $Directory)
    return @(Get-ChildItem -LiteralPath $Directory -File | Where-Object { $_.Extension -in ".yaml", ".yml", ".json" })
}

function Get-UnsafeContent {
    param([Parameter(Mandatory)] [string] $Path)

    # Comments may name the Secret or the NodePort; only the settings matter.
    $text = (@(Get-Content -LiteralPath $Path) | Where-Object { $_ -notmatch '^\s*#' }) -join "`n"
    $problems = [System.Collections.Generic.List[string]]::new()
    if ($text -match '(?m)^[\s"''-]*kind["'']?:\s*["'']?Secret\b') { $problems.Add("a Secret") }
    if ($text -match 'REPLACE_ME') { $problems.Add("a REPLACE_ME placeholder") }
    if ($text -match '(?m)^[\s"''-]*type["'']?:\s*["'']?(NodePort|LoadBalancer)\b') { $problems.Add("an externally exposed Service") }
    if ($text -match '(?m)^[\s"''-]*kind["'']?:\s*["'']?(Ingress|IngressRoute|Gateway|HTTPRoute)\b') { $problems.Add("an external route") }
    if ($text -match '(?m)^[\s"''-]*(externalIPs|hostPort|hostNetwork)["'']?:(?!\s*false\b)') { $problems.Add("a host or external address binding") }
    return $problems.ToArray()
}

# The detector has to recognize the files this check exists for.
foreach ($case in @(
    @{ Path = "examples/telemetry-processor/secret.example.yaml"; Expected = 2 },
    @{ Path = "examples/query-service/secret.example.yaml"; Expected = 2 },
    @{ Path = "overlays/ingestion-development/service-nodeport.yaml"; Expected = 1 }
)) {
    $found = @(Get-UnsafeContent -Path (Join-Path $kubernetesRoot $case.Path))
    Assert-True -What "$($case.Path) is recognized as unsafe to apply unattended ($($found -join ', '))" -Condition ($found.Count -eq $case.Expected)
}

foreach ($case in @(
    @{ Name = "an Ingress"; Text = "kind: Ingress"; Expected = 1 },
    @{ Name = "a host port"; Text = "          - hostPort: 8081"; Expected = 1 },
    @{ Name = "a comment about a NodePort"; Text = "# type: NodePort"; Expected = 0 }
)) {
    $sample = [System.IO.Path]::GetTempFileName()
    try {
        [System.IO.File]::WriteAllText($sample, $case.Text)
        Assert-True -What "$($case.Name) yields $($case.Expected) finding(s)" -Condition (@(Get-UnsafeContent -Path $sample).Count -eq $case.Expected)
    }
    finally { Remove-Item -LiteralPath $sample -Force }
}

$documentation = @(
    Get-ChildItem -LiteralPath (Join-Path $repoRoot "docs"), $kubernetesRoot -Recurse -File -Filter "*.md"
    Get-ChildItem -LiteralPath $repoRoot -File -Filter "*.md"
)
$directories = @(
    foreach ($file in $documentation) {
        $text = Get-Content -LiteralPath $file.FullName -Raw
        foreach ($match in [regex]::Matches($text, '-f\s+(?<path>infrastructure/kubernetes/[A-Za-z0-9_/.-]+)')) {
            # kubectl does not need a trailing slash. Without one, only a path that
            # is a directory counts; with one, a missing directory fails below.
            $named = $match.Groups["path"].Value.TrimEnd(".")
            if ($named.EndsWith("/") -or (Test-Path -LiteralPath (Join-Path $repoRoot $named) -PathType Container)) {
                $named.TrimEnd("/")
            }
        }
    }
) | Sort-Object -Unique

foreach ($service in "ingestion-service", "telemetry-processor", "query-service") {
    Assert-True -What "the documentation applies infrastructure/kubernetes/$service/" -Condition ($directories -contains "infrastructure/kubernetes/$service")
    Assert-True -What "infrastructure/kubernetes/$service/ holds manifests to check" -Condition (
        @(Get-AppliedManifest -Directory (Join-Path $kubernetesRoot $service)).Count -gt 0
    )
}

foreach ($directory in $directories) {
    $path = Join-Path $repoRoot $directory
    Assert-True -What "$directory/ exists" -Condition (Test-Path -LiteralPath $path -PathType Container)

    $problems = @(
        foreach ($manifest in Get-AppliedManifest -Directory $path) {
            $found = @(Get-UnsafeContent -Path $manifest.FullName)
            if ($found.Count -gt 0) { "$($manifest.Name) contains $($found -join ' and ')" }
        }
    )
    Assert-True -What "$directory/ is safe to apply as a whole $(if ($problems.Count -gt 0) { "($($problems -join '; '))" })" -Condition ($problems.Count -eq 0)
}

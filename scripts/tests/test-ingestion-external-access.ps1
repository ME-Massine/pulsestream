# Decision coverage for validate-ingestion-external-access.ps1 with the cluster
# and the network stubbed. The point is which exposure it checks and what it
# refuses: a secured cluster must never be told to open the development NodePort,
# and an unauthenticated request that gets through must fail the run.
#
#   powershell -File scripts\tests\test-ingestion-external-access.ps1
#   pwsh -File scripts/tests/test-ingestion-external-access.ps1
[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$script:Failures = 0
$validator = Join-Path $PSScriptRoot "..\validate-ingestion-external-access.ps1"

# Read by the global kubectl stub, which is called from inside a module.
$global:PulseStreamStub = @{}

function global:kubectl {
    $global:LASTEXITCODE = 0
    $request = "$($args[1])"
    if ($request -eq "deployment") {
        $env = @(if ($global:PulseStreamStub.Security) {
            @{ name = "PULSESTREAM_INGESTION_SECURITY_ENABLED"; value = $global:PulseStreamStub.Security }
        })
        return @{ spec = @{ template = @{ spec = @{ containers = @(@{ name = "ingestion-service"; env = $env }) } } } } |
            ConvertTo-Json -Depth 10 -Compress
    }
    if ($request -eq "service" -and $args -contains "--ignore-not-found") {
        if ($global:PulseStreamStub.NodePort) { return "service/ingestion-service-external" }
        return
    }
    if ($request -eq "ingressroutes.traefik.io" -and $global:PulseStreamStub.RouteHost) {
        $match = 'Host(`' + $global:PulseStreamStub.RouteHost + '`) && Method(`POST`) && Path(`/api/v1/events`)'
        return @{ spec = @{ routes = @(@{ match = $match }) } } | ConvertTo-Json -Depth 5 -Compress
    }
    $global:LASTEXITCODE = 1
    return "Error from server (NotFound)"
}

function Get-StubHttpStatus {
    param([string] $Uri, [string] $Method = "Get", [string] $Body, [string] $ContentType, [hashtable] $Headers = @{}, [int] $TimeoutSec)

    if ($Uri -like "http://*") {
        if ($global:PulseStreamStub.PlainHttp) { return 301 }
        throw "failed before a response was received"
    }
    if ($Method -ne "Post") { return $global:PulseStreamStub.PrivateStatus }
    if ($Headers.Authorization -eq "Bearer good") {
        $sent = $Body | ConvertFrom-Json
        if ("$($sent.tenantId)/$($sent.source)" -eq "tenant-a/source-a") { return 202 }
        return 403
    }
    return $global:PulseStreamStub.AnonymousStatus
}

# An alias, because the validator imports the real function into its own scope and
# PowerShell resolves aliases before functions.
Set-Alias -Name Invoke-HttpStatus -Value Get-StubHttpStatus

function Test-Case {
    param(
        [Parameter(Mandatory)] [string] $What,
        [hashtable] $Cluster = @{},
        [hashtable] $Argument = @{},
        # Empty means the run must succeed.
        [string] $ExpectedError = ""
    )

    $global:PulseStreamStub = @{ Security = "true"; RouteHost = "ingest.site.test"; AnonymousStatus = 401; PrivateStatus = 404 }
    foreach ($key in $Cluster.Keys) { $global:PulseStreamStub[$key] = $Cluster[$key] }

    # Explicit, so a token in the caller's environment cannot change the outcome.
    $parameters = @{ TimeoutSeconds = 1; IngestionToken = "" }
    foreach ($key in $Argument.Keys) { $parameters[$key] = $Argument[$key] }

    $message = ""
    try {
        & $validator @parameters | Out-Null
    } catch {
        $message = $_.Exception.Message
    }

    $ok = if ($ExpectedError) { $message -match $ExpectedError } else { $message -eq "" }
    if ($ok) {
        Write-Host "[ok] $What"
    } else {
        Write-Host "[fail] $What -> expected '$ExpectedError', got '$message'"
        $script:Failures++
    }
}

try {
    Test-Case "a secured cluster is checked through its HTTPS route"
    Test-Case "a secured cluster passes with -Production" -Argument @{ Production = $true }
    Test-Case "-Production refuses a cluster without producer security" -Cluster @{ Security = "false" } `
        -Argument @{ Production = $true } -ExpectedError "not the production overlay"
    Test-Case "-Production refuses a cluster that never set producer security" -Cluster @{ Security = $null } `
        -Argument @{ Production = $true } -ExpectedError "not the production overlay"
    Test-Case "a development cluster is still held to its NodePort" -Cluster @{ Security = "false" } `
        -ExpectedError "Only on a private development cluster"
    Test-Case "a NodePort next to production is rejected" -Cluster @{ NodePort = $true } -ExpectedError "bypasses HTTPS"
    Test-Case "a withdrawn route points to the reopen steps" -Cluster @{ RouteHost = $null } -ExpectedError "withdrawn while writes are paused"
    Test-Case "the placeholder hostname is rejected" -Cluster @{ RouteHost = "ingest.example.invalid" } -ExpectedError "no configured hostname"
    foreach ($status in 202, 400) {
        Test-Case "an unauthenticated request answered with $status is rejected" -Cluster @{ AnonymousStatus = $status } `
            -ExpectedError "got past producer authentication"
    }
    Test-Case "a gateway error is not mistaken for authentication" -Cluster @{ AnonymousStatus = 502 } -ExpectedError "did not reject an unauthenticated request"
    Test-Case "publicly routed health or metrics are rejected" -Cluster @{ PrivateStatus = 200 } -ExpectedError "must expose only POST"
    Test-Case "a plain HTTP listener is rejected" -Cluster @{ PlainHttp = $true } -ExpectedError "without TLS"
    Test-Case "a plain HTTP base URL is rejected" -Argument @{ BaseUrl = "http://ingest.site.test" } -ExpectedError "must be checked over https"
    Test-Case "the ingest test needs a token in production" -Argument @{ IncludeIngestTest = $true } -ExpectedError "needs PULSESTREAM_INGESTION_TOKEN"
    Test-Case "an authorized event is accepted" `
        -Argument @{ IncludeIngestTest = $true; IngestionToken = "good"; TenantId = "tenant-a"; Source = "source-a" }
    Test-Case "a token for another producer is reported" `
        -Argument @{ IncludeIngestTest = $true; IngestionToken = "good" } -ExpectedError "do not match the token's credential"
} finally {
    Remove-Item -Path Function:\kubectl -ErrorAction SilentlyContinue
    Remove-Variable -Name PulseStreamStub -Scope Global -ErrorAction SilentlyContinue
}

if ($script:Failures -gt 0) {
    throw "$script:Failures external access check(s) failed."
}
Write-Host "[ok] External access validation selects and enforces the right exposure on $($PSVersionTable.PSEdition) $($PSVersionTable.PSVersion)."

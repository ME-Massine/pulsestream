# Validates how ingestion-service is exposed outside the Kubernetes cluster.
#
# There are two supported exposures, and the live Deployment decides which one is
# checked. PULSESTREAM_INGESTION_SECURITY_ENABLED=true means production:
#
#   development  the unauthenticated HTTP NodePort added in #145 answers.
#   production   the HTTPS route from #273 answers with a trusted certificate,
#                rejects a request without a token, routes nothing but the write
#                API, and the development NodePort is absent.
#
# Pass -Production for acceptance runs. It fails when security is off instead of
# falling back to the development checks.
#
# The point of this script is that every HTTP request below is made from this
# machine, not from inside the cluster. A check running in a pod would pass
# against the ClusterIP Service alone and prove nothing about external exposure.
[CmdletBinding()]
param(
    [string] $Namespace = "default",
    # The NodePort Service under test, from
    # infrastructure/kubernetes/overlays/ingestion-development/service-nodeport.yaml.
    [string] $ServiceName = "ingestion-service-external",
    # Label selector of the workload behind it, as set in deployment.yaml.
    [string] $AppLabel = "ingestion-service",
    # Expected port mapping. These are asserted rather than read-and-trusted:
    # the documented address in the directory README depends on the node port
    # staying 30081, and routing is only correct if the Service forwards to the
    # container's named `http` port.
    [int] $ExpectedNodePort = 30081,
    [int] $ExpectedServicePort = 8081,
    [string] $ExpectedTargetPort = "http",
    # Require the production exposure instead of detecting it.
    [switch] $Production,
    [string] $DeploymentName = "ingestion-service",
    [string] $RouteName = "ingestion-https",
    # Used by -IncludeIngestTest in production. The tenant and source must be the
    # ones the token's credential is assigned. Prefer the environment variable,
    # which keeps the token out of shell history.
    [string] $IngestionToken = $env:PULSESTREAM_INGESTION_TOKEN,
    [string] $TenantId = "factory_01",
    [string] $Source = "validate-ingestion-external-access",
    # Base URL of the cluster from outside, e.g. http://192.168.49.2:30081. In
    # production it defaults to the hostname in the HTTPS route.
    # Left empty by default so the node address is discovered below; set it for
    # clusters whose nodes are not directly routable from the host (kind without
    # extraPortMappings, a remote cluster reached through a tunnel).
    [string] $BaseUrl = "",
    # Opt-in: POST a well-formed telemetry event to /api/v1/events, which
    # publishes a real record to telemetry.events.raw. Off by default because
    # every other check in this script is side-effect free; routing to the
    # ingest endpoint is proven without it by the rejected-body check.
    [switch] $IncludeIngestTest,
    [int] $TimeoutSeconds = 120
)

$ErrorActionPreference = "Stop"

Import-Module (Join-Path $PSScriptRoot "lib\PulseStreamValidation.psm1") -Force
Import-Module (Join-Path $PSScriptRoot "lib\PulseStreamKubernetes.psm1") -Force

$readinessPath = "/readyz"
$ingestPath = "/api/v1/events"

# Matches the telemetry event example in docs/architecture/event-schema.md.
function New-ProbeEvent {
    return @{
        eventId   = "evt_ext_probe_$([Guid]::NewGuid().ToString('N').Substring(0, 8))"
        tenantId  = $TenantId
        eventType = "telemetry.reading"
        timestamp = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        source    = $Source
        version   = "1.0"
        payload   = @{
            deviceId   = "sensor_1042"
            deviceType = "temperature-sensor"
            metric     = "temperature"
            value      = 28.4
            unit       = "C"
            location   = "zone-a"
        }
    } | ConvertTo-Json -Depth 5
}

# --- Exposure ----------------------------------------------------------------
$deployment = Invoke-KubectlJsonChecked `
    -KubectlArgs @("get", "deployment", $DeploymentName, "--namespace", $Namespace, "-o", "json") `
    -ErrorContext "Deployment '$DeploymentName' was not found in namespace '$Namespace'"
$securitySetting = @($deployment.spec.template.spec.containers |
    Where-Object { $_.name -eq $AppLabel } |
    ForEach-Object { $_.env } |
    Where-Object { $_.name -eq "PULSESTREAM_INGESTION_SECURITY_ENABLED" } |
    ForEach-Object { [string] $_.value })
$secured = $securitySetting.Count -eq 1 -and $securitySetting[0] -eq "true"

if ($Production -and -not $secured) {
    throw "Deployment '$DeploymentName' in namespace '$Namespace' does not set PULSESTREAM_INGESTION_SECURITY_ENABLED to 'true', so it is not the production overlay. Keep the public route withdrawn and follow infrastructure/kubernetes/overlays/ingestion-production/README.md."
}

if ($secured) {
    Write-Host "Validating production external access to '$DeploymentName' in namespace '$Namespace'..."

    if ($IncludeIngestTest -and [string]::IsNullOrWhiteSpace($IngestionToken)) {
        throw "-IncludeIngestTest needs PULSESTREAM_INGESTION_TOKEN in production, with the -TenantId and -Source its credential is assigned."
    }

    $nodePortService = Invoke-KubectlChecked `
        -KubectlArgs @("get", "service", $ServiceName, "--namespace", $Namespace, "--ignore-not-found", "-o", "name") `
        -ErrorContext "Could not check for Service '$ServiceName'"
    Confirm-Condition `
        -Condition ([string]::IsNullOrWhiteSpace($nodePortService)) `
        -SuccessMessage "the development NodePort Service '$ServiceName' is absent" `
        -FailureMessage "the development NodePort Service '$ServiceName' exists next to production ingestion and bypasses HTTPS. Delete it" `
        -Permanent

    if ([string]::IsNullOrWhiteSpace($BaseUrl)) {
        $route = Invoke-KubectlJsonChecked `
            -KubectlArgs @("get", "ingressroutes.traefik.io", $RouteName, "--namespace", $Namespace, "-o", "json") `
            -ErrorContext "The HTTPS route '$RouteName' was not found in namespace '$Namespace'. It is withdrawn while writes are paused; follow the reopen steps in infrastructure/kubernetes/overlays/ingestion-production/README.md"
        $hostMatch = [regex]::Match((@($route.spec.routes | ForEach-Object { $_.match }) -join " "), 'Host\(`([^`]+)`\)')
        Confirm-Condition `
            -Condition ($hostMatch.Success -and $hostMatch.Groups[1].Value -notlike "*.invalid") `
            -SuccessMessage "the HTTPS route serves host $($hostMatch.Groups[1].Value)" `
            -FailureMessage "the HTTPS route has no configured hostname (found '$($hostMatch.Groups[1].Value)')" `
            -Permanent
        $productionUrl = "https://$($hostMatch.Groups[1].Value)"
    } else {
        $productionUrl = $BaseUrl.TrimEnd("/")
    }
    Confirm-Condition `
        -Condition ($productionUrl -match '^https://') `
        -SuccessMessage "checking $productionUrl with certificate verification" `
        -FailureMessage "production ingestion must be checked over https, not '$productionUrl'" `
        -Permanent

    # A certificate that is not trusted for this hostname fails the request before
    # any status arrives, so receiving a 401 here also proves TLS. Statuses that
    # mean the request got past authentication are not worth retrying.
    Invoke-WithRetry -TimeoutSeconds $TimeoutSeconds -FailureMessage "$productionUrl$ingestPath did not reject an unauthenticated request with 401 over trusted TLS." -Operation {
        $status = Invoke-HttpStatus -Uri "$productionUrl$ingestPath" -Method Post -Body "{}"
        Confirm-Condition `
            -Condition ($status -notin @(200, 202, 400)) `
            -SuccessMessage "an unauthenticated POST does not reach the ingestion API" `
            -FailureMessage "an unauthenticated POST to $productionUrl$ingestPath returned $status, so it got past producer authentication. Withdraw the route" `
            -Permanent
        Confirm-Condition `
            -Condition ($status -eq 401) `
            -SuccessMessage "an unauthenticated POST over trusted TLS returned 401" `
            -FailureMessage "an unauthenticated POST to $productionUrl$ingestPath returned $status, not 401"
    }

    foreach ($privatePath in @($readinessPath, "/actuator/health", "/actuator/prometheus")) {
        $status = Invoke-HttpStatus -Uri "$productionUrl$privatePath"
        Confirm-Condition `
            -Condition ($status -eq 404) `
            -SuccessMessage "GET $privatePath is not routed" `
            -FailureMessage "GET $productionUrl$privatePath returned $status, not 404. The public route must expose only POST $ingestPath" `
            -Permanent
    }

    # Skipped for a custom port, where port 80 of the same host is something else.
    $productionUri = [Uri] $productionUrl
    if ($productionUri.IsDefaultPort) {
        $plainStatus = $null
        try {
            $plainStatus = Invoke-HttpStatus -Uri "http://$($productionUri.Host)$ingestPath" -Method Post -Body "{}"
        } catch {
            # No response is the expected result: the gateway has no HTTP listener.
            $plainStatus = $null
        }
        Confirm-Condition `
            -Condition ($null -eq $plainStatus) `
            -SuccessMessage "plain HTTP on port 80 does not answer" `
            -FailureMessage "http://$($productionUri.Host)$ingestPath answered with $plainStatus. Clients could send bearer tokens without TLS" `
            -Permanent
    }

    if ($IncludeIngestTest) {
        $acceptedStatus = Invoke-HttpStatus -Uri "$productionUrl$ingestPath" -Method Post -Body (New-ProbeEvent) `
            -Headers @{ Authorization = "Bearer $IngestionToken" }
        Confirm-Condition `
            -Condition ($acceptedStatus -eq 202) `
            -SuccessMessage "an authorized event returned 202" `
            -FailureMessage "an authorized event returned $acceptedStatus, not 202. A 403 means -TenantId and -Source do not match the token's credential" `
            -Permanent
    }

    Write-Host "[ok] production ingestion external access validation completed against $productionUrl."
    return
}

Write-Host "Validating development external access to '$ServiceName' in namespace '$Namespace'..."

# --- Service shape -----------------------------------------------------------
# Read once as JSON: the type, the port mapping, and the selector are all
# asserted, and three jsonpath reads would race a Service edited between calls.
$serviceJson = Invoke-KubectlChecked `
    -KubectlArgs @("get", "service", $ServiceName, "--namespace", $Namespace, "-o", "json") `
    -ErrorContext "Service '$ServiceName' was not found in namespace '$Namespace', and Deployment '$DeploymentName' does not enforce producer security. For production, follow infrastructure/kubernetes/overlays/ingestion-production/README.md. Only on a private development cluster, apply the ingestion-development overlay: it serves unauthenticated HTTP."

$service = $serviceJson | ConvertFrom-Json

Confirm-Condition `
    -Condition ($service.spec.type -eq "NodePort") `
    -SuccessMessage "Service '$ServiceName' is of type NodePort" `
    -FailureMessage "Service '$ServiceName' is of type '$($service.spec.type)', so it allocates no node port and is not reachable from outside the cluster" `
    -Permanent

$httpPort = @($service.spec.ports | Where-Object { $_.name -eq "http" })[0]

Confirm-Condition `
    -Condition ($null -ne $httpPort) `
    -SuccessMessage "Service '$ServiceName' exposes a port named 'http'" `
    -FailureMessage "Service '$ServiceName' has no port named 'http' (found: $(($service.spec.ports | ForEach-Object { $_.name }) -join ', '))" `
    -Permanent

Confirm-Condition `
    -Condition ([int] $httpPort.nodePort -eq $ExpectedNodePort) `
    -SuccessMessage "Node port is $ExpectedNodePort" `
    -FailureMessage "Node port is $($httpPort.nodePort), not the documented $ExpectedNodePort. The README address and this script both reference the pinned value" `
    -Permanent

Confirm-Condition `
    -Condition ([int] $httpPort.port -eq $ExpectedServicePort) `
    -SuccessMessage "Service port is $ExpectedServicePort" `
    -FailureMessage "Service port is $($httpPort.port), not $ExpectedServicePort" `
    -Permanent

Confirm-Condition `
    -Condition ("$($httpPort.targetPort)" -eq $ExpectedTargetPort) `
    -SuccessMessage "Traffic targets the container's named port '$ExpectedTargetPort'" `
    -FailureMessage "Service targets port '$($httpPort.targetPort)' instead of the container's named port '$ExpectedTargetPort'" `
    -Permanent

Confirm-Condition `
    -Condition ($service.spec.selector."app.kubernetes.io/name" -eq $AppLabel) `
    -SuccessMessage "Selector matches the '$AppLabel' pods" `
    -FailureMessage "Selector is app.kubernetes.io/name='$($service.spec.selector.'app.kubernetes.io/name')', which does not select the '$AppLabel' pods" `
    -Permanent

# --- Backends ----------------------------------------------------------------
# A NodePort with no ready backend still accepts a TCP connection on every node
# and then fails the request, so the endpoints are checked before the HTTP
# calls: it separates "nothing is deployed" from "routing is wrong".
Invoke-WithRetry -TimeoutSeconds $TimeoutSeconds -FailureMessage "Service '$ServiceName' never had a Ready endpoint." -Operation {
    $sliceJson = Invoke-KubectlChecked `
        -KubectlArgs @(
            "get", "endpointslice",
            "--namespace", $Namespace,
            "-l", "kubernetes.io/service-name=$ServiceName",
            "-o", "json"
        ) `
        -ErrorContext "Could not read the EndpointSlices of Service '$ServiceName'"

    $readyAddresses = @(($sliceJson | ConvertFrom-Json).items |
        ForEach-Object { $_.endpoints } |
        Where-Object { $_.conditions.ready -eq $true } |
        ForEach-Object { $_.addresses })

    Confirm-Condition `
        -Condition (@($readyAddresses).Count -ge 1) `
        -SuccessMessage "Service '$ServiceName' has $(@($readyAddresses).Count) Ready endpoint(s): $($readyAddresses -join ', ')" `
        -FailureMessage "Service '$ServiceName' has no Ready endpoint, so the node port has nothing to forward to"
}

# --- External address --------------------------------------------------------
# Candidates rather than one derived address: which one answers depends on how
# the cluster runs. A node's ExternalIP is reachable when it exists; a
# single-node cluster on this machine publishes the port on the host, so
# localhost works there and the node's InternalIP often does not.
if ([string]::IsNullOrWhiteSpace($BaseUrl)) {
    $nodesJson = Invoke-KubectlChecked `
        -KubectlArgs @("get", "nodes", "-o", "json") `
        -ErrorContext "Could not list cluster nodes"

    $nodeAddresses = @(($nodesJson | ConvertFrom-Json).items | ForEach-Object { $_.status.addresses })
    $candidateHosts = @(
        @($nodeAddresses | Where-Object { $_.type -eq "ExternalIP" } | ForEach-Object { $_.address })
        @($nodeAddresses | Where-Object { $_.type -eq "InternalIP" } | ForEach-Object { $_.address })
        "localhost"
    ) | Select-Object -Unique

    $candidateUrls = @($candidateHosts | ForEach-Object { "http://$($_):$ExpectedNodePort" })
} else {
    $candidateUrls = @($BaseUrl.TrimEnd("/"))
}

# --- Reachability ------------------------------------------------------------
# The first request is retried: the candidates are tried in order and the pods
# may still be starting, so a single sweep would report an unreachable cluster
# for a rollout that is seconds from Ready.
$baseUrl = Invoke-WithRetry -TimeoutSeconds $TimeoutSeconds -FailureMessage "No node address answered $readinessPath on port $ExpectedNodePort. Tried: $($candidateUrls -join ', '). If the cluster's nodes are not routable from this machine (kind without extraPortMappings), pass -BaseUrl or use kubectl port-forward." -Operation {
    foreach ($candidate in $candidateUrls) {
        $body = $null
        try {
            $body = Invoke-TextGet -Uri "$candidate$readinessPath"
        } catch {
            # Not reachable on this address; the next candidate may be the one.
            $body = $null
        }

        if ($null -ne $body) {
            # Actuator's readiness probe group returns {"status":"UP"}. Anything
            # else answering on this port is not the ingestion-service, which is
            # a permanent failure rather than something to keep retrying.
            Confirm-Condition `
                -Condition ($body -match '"status"\s*:\s*"UP"') `
                -SuccessMessage "$candidate$readinessPath answered from outside the cluster with status UP" `
                -FailureMessage "$candidate$readinessPath answered, but the body was '$body' instead of a readiness state of UP. Something other than ingestion-service is serving port $ExpectedNodePort" `
                -Permanent

            return $candidate
        }
    }

    throw "None of the candidate addresses answered yet"
}

# --- Routing -----------------------------------------------------------------
# Reaching /readyz only proves the port reaches the application. This proves the
# ingest path is routed too: an empty body reaches TelemetryController and is
# rejected by bean validation with 400. A 404 here would mean the port reaches
# some other application, and a 405 that the route exists for another method.
#
# The 400 is an expected result here, not an error, but Invoke-WebRequest raises
# it as a terminating error whose type differs between Windows PowerShell and
# PowerShell 7. Invoke-HttpStatus normalizes that difference; see its comment in
# lib\PulseStreamValidation.psm1.
$rejectedStatus = Invoke-HttpStatus `
    -Uri "$baseUrl$ingestPath" `
    -Method Post `
    -Body "{}" `
    -ContentType "application/json"

Confirm-Condition `
    -Condition ($rejectedStatus -eq 400) `
    -SuccessMessage "POST $ingestPath with an empty body returned 400, so the request was routed to the ingest endpoint and rejected by validation" `
    -FailureMessage "POST $baseUrl$ingestPath with an empty body returned $rejectedStatus, not the expected 400. A 404 means port $ExpectedNodePort does not route to the ingestion API" `
    -Permanent

if ($IncludeIngestTest) {
    # This publishes a record to telemetry.events.raw, which is why it is opt-in.
    # Read through the same helper as the check above, so a rejected event
    # reports the status it actually returned instead of aborting on the
    # exception Invoke-WebRequest raises for a non-2xx response.
    $acceptedStatus = Invoke-HttpStatus `
        -Uri "$baseUrl$ingestPath" `
        -Method Post `
        -Body (New-ProbeEvent) `
        -ContentType "application/json"

    Confirm-Condition `
        -Condition ($acceptedStatus -eq 202) `
        -SuccessMessage "POST $ingestPath with a valid event returned 202, so an external client can ingest telemetry" `
        -FailureMessage "POST $baseUrl$ingestPath with a valid event returned $acceptedStatus, not the expected 202" `
        -Permanent
}

Write-Host "[ok] ingestion-service external access validation completed against $baseUrl."

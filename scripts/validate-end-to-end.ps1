# Deploys the committed manifests to a disposable kind cluster, sends one event
# through the HTTP API, and waits for its row in PostgreSQL.
#
# Every other check looks at one service at a time. This one covers what only
# shows up between them: producer settings the Kafka client rejects, a topic or
# address that does not match, a NetworkPolicy that blocks a needed connection,
# and database grants that are missing.
#
# The service directories are applied exactly as release-and-promotion.md
# describes. Only the image reference is replaced, in a temporary copy, so the
# code under test is this checkout and not the last promoted release.
#
# Usage, with kind on PATH:
#   kind create cluster --name pulsestream-e2e --image <KIND_NODE_IMAGE from ci.yml>
#   ./scripts/validate-end-to-end.ps1 -Context kind-pulsestream-e2e
#   kind delete cluster --name pulsestream-e2e
[CmdletBinding()]
param(
    # A kind context. Any other context is refused, because this script creates
    # credentials and applies workloads in the default namespace.
    [Parameter(Mandatory)] [string] $Context,
    [string] $KindPath = "kind",
    # Keep in step with infrastructure/kubernetes/kafka/README.md.
    [string] $StrimziVersion = "1.1.0",
    [string] $PostgresImage = "postgres:16",
    # Skip the build and use images already tagged pulsestream/<service>:e2e.
    [switch] $SkipBuild,
    [int] $LocalPort = 18081,
    # How long an accepted event may take to reach PostgreSQL.
    [int] $DeliverySeconds = 30
)

$ErrorActionPreference = "Stop"

Import-Module (Join-Path $PSScriptRoot "lib/PulseStreamValidation.psm1") -Force
Import-Module (Join-Path $PSScriptRoot "lib/PulseStreamKubernetes.psm1") -Force
Import-Module (Join-Path $PSScriptRoot "lib/PulseStreamRelease.psm1") -Force

if ($Context -notmatch '^kind-(?<cluster>[a-z0-9.-]+)$') {
    throw "Context '$Context' is not a kind cluster. This script only runs against a disposable kind cluster."
}
$clusterName = $Matches["cluster"]

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$kubernetesRoot = Join-Path $repoRoot "infrastructure/kubernetes"
$services = @("telemetry-processor", "ingestion-service", "query-service")
$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ("pulsestream-e2e-" + [guid]::NewGuid().ToString("N"))
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Invoke-Cluster {
    param([Parameter(Mandatory)] [string[]] $Arguments, [Parameter(Mandatory)] [string] $ErrorContext)
    return Invoke-KubectlChecked -KubectlArgs (@("--context", $Context, "--namespace", "default") + $Arguments) -ErrorContext $ErrorContext
}

function Invoke-Native {
    param([Parameter(Mandatory)] [string] $FilePath, [Parameter(Mandatory)] [string[]] $Arguments)
    # Build tools report progress on stderr, which Windows PowerShell 5.1 would
    # turn into a terminating error.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try { & $FilePath @Arguments 2>&1 | ForEach-Object { Write-Host $_ } }
    finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0) { throw "$FilePath $($Arguments[0]) failed (exit $LASTEXITCODE)." }
}

function Invoke-Apply {
    param([Parameter(Mandatory)] [string] $Path)
    Invoke-Cluster -Arguments @("apply", "-f", $Path) -ErrorContext "Could not apply '$Path'" | Write-Host
}

function New-CredentialSecret {
    param([string] $Name, [string] $Username, [string] $Password)
    Invoke-Cluster -ErrorContext "Could not create Secret '$Name'" -Arguments @(
        "create", "secret", "generic", $Name,
        "--from-literal=PULSESTREAM_POSTGRES_USERNAME=$Username",
        "--from-literal=PULSESTREAM_POSTGRES_PASSWORD=$Password"
    ) | Write-Host
}

function Invoke-Sql {
    param([Parameter(Mandatory)] [string] $Sql, [string] $Role = "pulsestream")
    return (Invoke-Cluster -ErrorContext "PostgreSQL statement failed" -Arguments @(
        "exec", "deployment/postgres", "--", "psql", "-v", "ON_ERROR_STOP=1", "-U", $Role, "-d", "pulsestream", "-Atqc", $Sql
    )).Trim()
}

# Whether a pod that no NetworkPolicy names can open a connection: open or blocked.
function Get-Reachability {
    param([Parameter(Mandatory)] [string] $Service, [Parameter(Mandatory)] [int] $Port)
    return (Invoke-Cluster -ErrorContext "Could not run the connection probe" -Arguments @(
        "exec", "deployment/postgres", "--", "bash", "-c",
        "if timeout 5 bash -c 'exec 3<>/dev/tcp/$Service/$Port' 2>/dev/null; then echo open; else echo blocked; fi"
    )).Trim()
}

function Deploy-Service {
    param([Parameter(Mandatory)] [string] $Service)

    $rendered = Join-Path $scratch $Service
    Copy-Item -LiteralPath (Join-Path $kubernetesRoot $Service) -Destination $rendered -Recurse
    $deployment = Join-Path $rendered "deployment.yaml"
    $image = @(Get-ManifestImageReference -Path $deployment | Where-Object { $_.Container -eq $Service })[0].Image
    Set-ManifestImageReference -Path $deployment -Repository "$($image.Registry)/$($image.Repository)" -NewReference "docker.io/pulsestream/${Service}:e2e" | Out-Null

    Invoke-Apply -Path $rendered
    Invoke-Cluster -Arguments @("rollout", "status", "deployment/$Service", "--timeout=300s") -ErrorContext "'$Service' did not become ready" | Write-Host
}

$portForward = $null
$succeeded = $false
New-Item -ItemType Directory -Path $scratch | Out-Null
try {
    Invoke-Cluster -Arguments @("get", "nodes") -ErrorContext "Cluster '$Context' is not reachable" | Write-Host

    Write-Host "=== Images ==="
    if (-not $SkipBuild) {
        foreach ($service in $services) {
            Invoke-Native -FilePath "docker" -Arguments @("build", "--quiet", "--provenance=false", "-t", "pulsestream/${service}:e2e", (Join-Path $repoRoot "services/$service"))
        }
    }
    Invoke-Native -FilePath $KindPath -Arguments (@("load", "docker-image", "--name", $clusterName) + @($services | ForEach-Object { "pulsestream/${_}:e2e" }))

    Write-Host "=== Kafka ==="
    $operator = Join-Path $scratch "strimzi.yaml"
    Invoke-WithRetry -TimeoutSeconds 60 -FailureMessage "Could not download Strimzi $StrimziVersion." -Operation {
        Invoke-WebRequest -UseBasicParsing -TimeoutSec 60 -OutFile $operator `
            -Uri "https://github.com/strimzi/strimzi-kafka-operator/releases/download/$StrimziVersion/strimzi-cluster-operator-$StrimziVersion.yaml"
    }
    $operatorText = [System.IO.File]::ReadAllText($operator) -replace 'namespace: .*', 'namespace: default'
    [System.IO.File]::WriteAllText($operator, $operatorText, $utf8)
    # The CRDs exceed the annotation size that client-side apply would write.
    Invoke-Cluster -Arguments @("apply", "--server-side", "-f", $operator) -ErrorContext "Could not install Strimzi" | Out-Null
    Invoke-Cluster -Arguments @("wait", "--for=condition=Available", "deployment/strimzi-cluster-operator", "--timeout=300s") -ErrorContext "The Strimzi operator did not start" | Write-Host
    Invoke-Apply -Path (Join-Path $kubernetesRoot "kafka")

    Write-Host "=== PostgreSQL ==="
    $ownerPassword = [guid]::NewGuid().ToString("N")
    $readerPassword = [guid]::NewGuid().ToString("N")
    New-CredentialSecret -Name "telemetry-processor-secret" -Username "pulsestream" -Password $ownerPassword
    New-CredentialSecret -Name "query-service-secret" -Username "pulsestream_query" -Password $readerPassword
    $database = Join-Path $scratch "postgres.yaml"
    [System.IO.File]::WriteAllText($database, @"
apiVersion: v1
kind: Service
metadata:
  name: postgres
spec:
  selector:
    app: postgres
  ports:
    - port: 5432
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: postgres
spec:
  selector:
    matchLabels:
      app: postgres
  template:
    metadata:
      labels:
        app: postgres
    spec:
      containers:
        - name: postgres
          image: $PostgresImage
          env:
            - name: POSTGRES_DB
              value: pulsestream
            - name: POSTGRES_USER
              value: pulsestream
            - name: POSTGRES_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: telemetry-processor-secret
                  key: PULSESTREAM_POSTGRES_PASSWORD
          readinessProbe:
            exec:
              command: ["pg_isready", "-h", "127.0.0.1", "-U", "pulsestream"]
            periodSeconds: 2
"@, $utf8)
    Invoke-Apply -Path $database
    Invoke-Cluster -Arguments @("rollout", "status", "deployment/postgres", "--timeout=180s") -ErrorContext "PostgreSQL did not become ready" | Write-Host
    Invoke-Cluster -Arguments @("wait", "kafka/pulsestream", "--for=condition=Ready", "--timeout=600s") -ErrorContext "The Kafka cluster did not become ready" | Write-Host
    Invoke-Cluster -Arguments @("wait", "kafkatopic", "--all", "--for=condition=Ready", "--timeout=120s") -ErrorContext "The Kafka topics were not created" | Write-Host

    Write-Host "=== Services ==="
    Invoke-Apply -Path (Join-Path $kubernetesRoot "network-policies")
    # The processor owns the schema, so it goes first. The query role can only be
    # granted access once the tables exist (docs/api/processed-telemetry.md).
    Deploy-Service -Service "telemetry-processor"
    # The grants are read from that document, so an incomplete list there fails here.
    # The password is in a statement of its own: PostgreSQL logs failed statements.
    Invoke-Sql -Sql "CREATE ROLE pulsestream_query LOGIN PASSWORD '$readerPassword'" | Out-Null
    $grants = @(Get-Content -LiteralPath (Join-Path $repoRoot "docs/api/processed-telemetry.md") |
        Where-Object { $_ -match '^GRANT .+ TO pulsestream_query;$' } | Select-Object -Unique)
    if ($grants.Count -eq 0) { throw "docs/api/processed-telemetry.md lists no grants for pulsestream_query." }
    Invoke-Sql -Sql ($grants -join " ") | Out-Null
    Deploy-Service -Service "ingestion-service"
    Deploy-Service -Service "query-service"

    Write-Host "=== Checks ==="
    foreach ($expected in @(
        @{ Name = "telemetry-processor-secret"; Password = $ownerPassword },
        @{ Name = "query-service-secret"; Password = $readerPassword }
    )) {
        $encoded = Invoke-Cluster -Arguments @("get", "secret", $expected.Name, "-o", "jsonpath={.data.PULSESTREAM_POSTGRES_PASSWORD}") -ErrorContext "Could not read Secret '$($expected.Name)'"
        $actual = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded.Trim()))
        Confirm-Condition -Condition ($actual -ceq $expected.Password) `
            -SuccessMessage "Applying the service directories kept the credentials in '$($expected.Name)'" `
            -FailureMessage "Applying the service directories replaced the credentials in '$($expected.Name)'"
    }
    $serviceTypes = Invoke-Cluster -Arguments @("get", "services", "-o", "jsonpath={.items[*].spec.type}") -ErrorContext "Could not list Services"
    Confirm-Condition -Condition ($serviceTypes -match "ClusterIP" -and $serviceTypes -notmatch "NodePort|LoadBalancer") `
        -SuccessMessage "No Service is exposed outside the cluster" `
        -FailureMessage "A Service is exposed outside the cluster: $serviceTypes"

    # Without the first check, a broken probe would look like an enforced policy.
    $allowed = Get-Reachability -Service "ingestion-service" -Port 8081
    Confirm-Condition -Condition ($allowed -eq "open") `
        -SuccessMessage "The connection probe reaches ingestion-service, which admits every pod" `
        -FailureMessage "The connection probe cannot reach ingestion-service: $allowed"
    $denied = Get-Reachability -Service "telemetry-processor" -Port 8082
    Confirm-Condition -Condition ($denied -eq "blocked") `
        -SuccessMessage "NetworkPolicies are enforced: the same probe cannot reach telemetry-processor" `
        -FailureMessage "NetworkPolicies are not enforced: an unrelated pod reached telemetry-processor ($denied)"

    $forwardArguments = @("--context", $Context, "--namespace", "default", "port-forward", "service/ingestion-service", "${LocalPort}:8081")
    $portForward = Start-Process -FilePath "kubectl" -ArgumentList $forwardArguments -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $scratch "forward.log") -RedirectStandardError (Join-Path $scratch "forward.err.log")
    Invoke-WithRetry -TimeoutSeconds 60 -FailureMessage "ingestion-service is not reachable through the port-forward." -Operation {
        Confirm-Condition -Condition ((Invoke-HttpStatus -Uri "http://127.0.0.1:$LocalPort/readyz") -eq 200) `
            -SuccessMessage "ingestion-service is reachable" -FailureMessage "ingestion-service is not ready"
    }

    $eventId = "evt-e2e-" + [guid]::NewGuid().ToString("N")
    $body = @{
        eventId = $eventId; tenantId = "factory-e2e"; eventType = "telemetry.reading"
        timestamp = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ"); source = "end-to-end-check"; version = "1.0"
        payload = @{ deviceId = "sensor-e2e"; deviceType = "temperature-sensor"; metric = "temperature"; value = 21.5; unit = "C"; location = "zone-a" }
    } | ConvertTo-Json -Depth 4
    # The first publish creates the producer, and a slow runner can exceed the 5 s
    # publish timeout. Retry 503 briefly; the processor ignores a repeated event ID.
    Invoke-WithRetry -TimeoutSeconds 30 -FailureMessage "Event $eventId was not accepted within 30 seconds." -Operation {
        $status = Invoke-HttpStatus -Uri "http://127.0.0.1:$LocalPort/api/v1/events" -Method "Post" -Body $body -TimeoutSec 30
        Confirm-Condition -Permanent:($status -ne 503) -Condition ($status -eq 202) `
            -SuccessMessage "Event $eventId was accepted with 202" `
            -FailureMessage "Posting event $eventId returned $status, expected 202"
    }
    $accepted = [System.Diagnostics.Stopwatch]::StartNew()

    Invoke-WithRetry -TimeoutSeconds $DeliverySeconds -FailureMessage "Event $eventId did not reach PostgreSQL within $DeliverySeconds seconds." -Operation {
        $rows = Invoke-Sql -Sql "SELECT count(*) FROM platform.processed_telemetry WHERE event_id = '$eventId' AND tenant_id = 'factory-e2e'"
        Confirm-Condition -Condition ($rows -eq "1") `
            -SuccessMessage "Event $eventId has exactly one row after $([math]::Round($accepted.Elapsed.TotalSeconds, 1)) s" `
            -FailureMessage "Event $eventId has $rows rows, expected 1."
    }

    # The query API answers 401 until an identity provider is integrated, so read
    # the tables its repositories join as its database role instead.
    $visible = Invoke-Sql -Role "pulsestream_query" -Sql ("SELECT count(*) FROM platform.processed_telemetry p " +
        "JOIN platform.event_classifications c ON c.event_id = p.event_id WHERE p.event_id = '$eventId'")
    Confirm-Condition -Condition ($visible -eq "1") `
        -SuccessMessage "The query role can read the event with its classification" `
        -FailureMessage "The query role sees $visible rows for event $eventId, expected 1"
    Invoke-Sql -Role "pulsestream_query" -Sql "SELECT count(*) FROM platform.anomalies" | Out-Null
    Write-Host "[ok] The query role can read anomalies"
    $succeeded = $true
}
finally {
    if (-not $succeeded) {
        Write-Host "=== Diagnostics ==="
        foreach ($arguments in @(
            @("get", "pods", "-o", "wide"),
            @("get", "events", "--sort-by=.lastTimestamp"),
            @("logs", "deployment/strimzi-cluster-operator", "--tail=40"),
            @("logs", "deployment/postgres", "--tail=40"),
            @("logs", "-l", "app.kubernetes.io/name=telemetry-processor", "--tail=80", "--prefix"),
            @("logs", "-l", "app.kubernetes.io/name=ingestion-service", "--tail=80", "--prefix"),
            @("logs", "-l", "app.kubernetes.io/name=query-service", "--tail=80", "--prefix")
        )) {
            Write-Host "--- kubectl $($arguments -join ' ')"
            Write-Host (Invoke-Kubectl -KubectlArgs (@("--context", $Context, "--namespace", "default") + $arguments)).Output
        }
    }
    if ($null -ne $portForward -and -not $portForward.HasExited) { Stop-Process -Id $portForward.Id -Force }
    if (Test-Path -LiteralPath $scratch) { Remove-Item -LiteralPath $scratch -Recurse -Force -ErrorAction SilentlyContinue }
}

Write-Host "[ok] An event travels from the HTTP API to PostgreSQL on the committed manifests." -ForegroundColor Green

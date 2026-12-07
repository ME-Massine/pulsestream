[CmdletBinding()]
param(
    [string] $Namespace = "default",
    [ValidatePattern('^[a-z0-9][a-z0-9-]*$')] [string] $KafkaClusterName = "pulsestream",
    [ValidateRange(1, 65535)] [int] $BootstrapPort = 9092,
    [string] $IngestionKafkaUserSecret = "ingestion-service",
    [string] $ProcessorKafkaUserSecret = "telemetry-processor",
    [string] $RevokedKafkaUserSecret,
    [string] $ClientImage = "quay.io/strimzi/kafka:1.1.0-kafka-4.3.0",
    [int] $TimeoutSeconds = 120
)

$ErrorActionPreference = "Stop"
Import-Module (Join-Path $PSScriptRoot "lib/PulseStreamKubernetes.psm1") -Force

$kafka = Invoke-KubectlJsonChecked -KubectlArgs @("get", "kafka", $KafkaClusterName, "-n", $Namespace, "-o", "json") `
    -ErrorContext "Kafka resource is unavailable"
$listeners = @($kafka.spec.kafka.listeners)
if ($listeners.Count -ne 1 -or $listeners[0].type -ne "internal" -or $listeners[0].port -ne $BootstrapPort -or
    $listeners[0].tls -ne $true -or $listeners[0].authentication.type -ne "scram-sha-512" -or
    $kafka.spec.kafka.authorization.type -ne "simple") {
    throw "Expected a single internal TLS/SCRAM listener with simple authorization."
}

$bootstrap = "$KafkaClusterName-kafka-bootstrap:$BootstrapPort"
$config = "/tmp/pulsestream-kafka.properties"
$bin = "/opt/kafka/bin"
$raw = "$bin/kafka-get-offsets.sh --bootstrap-server $bootstrap --topic telemetry.events.raw"
$offsetResult = '(?m)^telemetry\.events\.raw:\d+:\d+'
$runId = [Guid]::NewGuid().ToString("N").Substring(0, 8)

function Test-KafkaProbe {
    param(
        [string] $Name,
        [string] $Secret,
        [string] $Command,
        [string] $ExpectedFailure
    )

    $result = Invoke-KafkaClientCommand -Namespace $Namespace -PodName "kafka-security-$Name-$runId" `
        -Image $ClientImage -KafkaUserSecret $Secret -KafkaClusterName $KafkaClusterName `
        -Command $Command -TimeoutSeconds $TimeoutSeconds
    if ($ExpectedFailure) {
        # Some Kafka console tools log the broker rejection and exit zero.
        if ($result.Output -notmatch $ExpectedFailure -or $result.Output -match $offsetResult) {
            throw "$Name did not report the expected Kafka rejection ($ExpectedFailure)."
        }
    } elseif ($result.ExitCode -ne 0 -or $result.Output -notmatch $offsetResult) {
        throw "$Name could not read raw topic offsets using TLS/SCRAM."
    }
    Write-Host "[ok] $Name"
}

Test-KafkaProbe -Name "ingestion-authenticated" -Secret $IngestionKafkaUserSecret -Command "$raw --command-config $config"
Test-KafkaProbe -Name "processor-authenticated" -Secret $ProcessorKafkaUserSecret -Command "$raw --command-config $config"
Test-KafkaProbe -Name "topic-denied" -Secret $IngestionKafkaUserSecret `
    -Command "$bin/kafka-console-consumer.sh --bootstrap-server $bootstrap --consumer.config $config --topic telemetry.events.processed --partition 0 --offset latest --timeout-ms 5000" `
    -ExpectedFailure 'TopicAuthorizationException|TOPIC_AUTHORIZATION_FAILED|authorization failed for topics'
Test-KafkaProbe -Name "group-denied" -Secret $ProcessorKafkaUserSecret `
    -Command "/opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server $bootstrap --describe --group kafka-security-denied-$runId --command-config $config" `
    -ExpectedFailure 'GroupAuthorizationException|GROUP_AUTHORIZATION_FAILED|authorization failed for group'

$withoutTrust = "sed '/^ssl.truststore/d' $config > /tmp/untrusted.properties"
Test-KafkaProbe -Name "untrusted-ca" -Secret $IngestionKafkaUserSecret `
    -Command "$withoutTrust; $raw --command-config /tmp/untrusted.properties" `
    -ExpectedFailure 'SslAuthenticationException|SSLHandshakeException'

# Preserve the username and replace only the password in the in-pod copy.
$wrongPassword = "sed -E 's/password=[^;]+/password=`"invalid-$runId`"/' $config > /tmp/invalid.properties"
Test-KafkaProbe -Name "wrong-password" -Secret $IngestionKafkaUserSecret `
    -Command "$wrongPassword; $raw --command-config /tmp/invalid.properties" `
    -ExpectedFailure 'SaslAuthenticationException|invalid credentials'

# Kafka's CLI suppresses the client disconnect at its default log level. Enable
# just the network client messages so a timeout alone cannot pass these probes.
$transportLogging = @'
cat > /tmp/kafka-probe-log.properties <<'EOF'
appender.console.type=Console
appender.console.name=console
appender.console.layout.type=PatternLayout
appender.console.layout.pattern=%m%n
rootLogger.level=error
rootLogger.appenderRef.console.ref=console
logger.network.name=org.apache.kafka.clients.NetworkClient
logger.network.level=info
EOF
export KAFKA_LOG4J_OPTS=-Dlog4j2.configurationFile=/tmp/kafka-probe-log.properties
'@
$withoutSasl = "sed -e 's/^security.protocol=.*/security.protocol=SSL/' -e '/^sasl\./d' $config > /tmp/no-sasl.properties"
Test-KafkaProbe -Name "missing-credentials" -Secret $IngestionKafkaUserSecret `
    -Command "$transportLogging`n$withoutSasl; $raw --command-config /tmp/no-sasl.properties" `
    -ExpectedFailure 'disconnected|DisconnectException|authentication failed'

# Send a plaintext Kafka ApiVersions v0 request over a successfully opened TCP
# connection. An EOF or TLS alert is a rejection. A timeout or Kafka reply fails.
$plaintext = @'
exec 3<>/dev/tcp/{{HOST}}/{{PORT}}
printf '\x00\x00\x00\x0a\x00\x12\x00\x00\x00\x00\x00\x01\x00\x00' >&3
response=$(timeout 8s od -An -N 1 -tu1 <&3)
case "${response//[[:space:]]/}" in
  ""|21) echo "PLAINTEXT_REJECTED" ;;
  *) exit 1 ;;
esac
'@
$plaintext = $plaintext.Replace("{{HOST}}", "$KafkaClusterName-kafka-bootstrap").Replace("{{PORT}}", [string] $BootstrapPort)
Test-KafkaProbe -Name "plaintext-denied" -Secret $IngestionKafkaUserSecret `
    -Command $plaintext -ExpectedFailure '^PLAINTEXT_REJECTED\s*$'

if ($RevokedKafkaUserSecret) {
    Test-KafkaProbe -Name "revoked-credentials" -Secret $RevokedKafkaUserSecret `
        -Command "$raw --command-config $config" -ExpectedFailure 'SaslAuthenticationException|invalid credentials'
}

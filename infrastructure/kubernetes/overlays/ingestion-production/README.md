# Secure external ingestion

Traefik Proxy 3.8.0 (Helm chart 43.0.0) terminates TLS and forwards one exact HTTPS route to the ingestion ClusterIP. The backend hop uses HTTP inside the trusted cluster network. A NetworkPolicy-enforcing CNI is required. The production NetworkPolicy admits Traefik, same-namespace callers, and the Prometheus server. The ingestion service authenticates every POST even when reached directly on the ClusterIP.

## Pin the production image

In the deployment checkout, pin [the production overlay](Kustomization) to the intended authentication-capable release:

```sh
pwsh -File scripts/pin-production-ingestion-image.ps1 -ReleaseVersion <version>
```

The script copies the ingestion image from that release's `images.lock.json` into the overlay, then checks every platform image against the same lock. Do not apply the overlay if it fails. Run it for each upgrade or rollback and inspect the image in the rendered Deployment with `kubectl kustomize infrastructure/kubernetes/overlays/ingestion-production` before applying it.

The committed override uses a reserved `.invalid` registry. Until a reviewed digest is supplied, Kubernetes cannot pull an ingestion image from this overlay.

## Configure and stage

Set `WORKLOAD_NAMESPACE` in the deployment shell to the confirmed namespace for ingestion. Use this same value for the workload, certificate, route, and recovery commands.

1. Provision a DNS hostname, a port-443 LoadBalancer that supports `allocateLoadBalancerNodePorts: false`, and cert-manager v1.21.3 with an ACME DNS-01 ClusterIssuer named `ingestion-acme-dns01`. Use a Kubernetes release covered by the [cert-manager support matrix](https://cert-manager.io/docs/releases/). Manage DNS-provider credentials through the platform secret store. DNS-01 allows issuance without an HTTP listener. Use a separate staging ClusterIssuer during preflight, then restore the manifest's production issuer reference before opening the route.
2. In a deployment checkout, replace `ingest.example.invalid` in [the certificate](edge/certificate.yaml) and [the route](edge/route.yaml). If ingestion is outside the default namespace, set the Traefik CRD provider's watched namespace in [the chart values](traefik-values.yaml). Deploy the release in `ingress-system` as `ingestion-edge` so the NetworkPolicy and Prometheus selectors match.
3. Provision a private Redis TLS primary or primary endpoint on port 6379, with authentication, a certificate trusted by the ingestion JVM, and capacity for all active producers. Use a no-eviction policy for quota keys. Match the Redis endpoint's effective destination CIDR in the production overlay. Use a Redis credential restricted to the quota key prefix `pulsestream:ingestion:quota:*` and allow script execution and the commands used by the quota script. Configure a trusted JVM CA bundle for private issuers.
4. Create a Secret called `ingestion-security` in the workload namespace using the platform secret store. Supply `redis-host`, `redis-username`, and `redis-password` as separate values. The Redis connection uses TLS on port 6379. Supply `credentials.json` in the shape below. Generate each token from 32 cryptographically random bytes encoded as unpadded base64url. Store the lowercase SHA-256 of the **ASCII token string** in the registry and deliver the token through the producer's secret store. Tenant and source are exact, case-sensitive identifiers.

   ```json
   {
     "credentials": [
       {"tenantId": "factory-01", "source": "sensor-gateway", "sha256": "<64 lowercase hex characters>"}
     ]
   }
   ```

5. For the first secure cutover, schedule an ingestion write outage and follow [Pause ingestion writes](#pause-ingestion-writes). The procedure also covers clusters where Traefik has yet to be installed. After every old backend has exited, apply the production overlay with the [pinned image](#pin-the-production-image). The overlay restores the HPA. Keep normal producers paused.

   ```sh
   : "${WORKLOAD_NAMESPACE:?Set the confirmed ingestion namespace}"
   helm upgrade --install ingestion-edge traefik --repo https://traefik.github.io/charts \
     --version 43.0.0 --namespace ingress-system --create-namespace \
     -f infrastructure/kubernetes/overlays/ingestion-production/traefik-values.yaml
   kubectl -n "$WORKLOAD_NAMESPACE" apply -k infrastructure/kubernetes/overlays/ingestion-production
   kubectl -n "$WORKLOAD_NAMESPACE" rollout status deployment/ingestion-service
   kubectl -n "$WORKLOAD_NAMESPACE" apply -f infrastructure/kubernetes/overlays/ingestion-production/edge/certificate.yaml
   kubectl -n "$WORKLOAD_NAMESPACE" wait certificate/ingestion-tls --for=condition=Ready --timeout=5m
   ```

6. Point DNS to the Traefik LoadBalancer and obtain the public-trust certificate using the production issuer. Follow [Verify before reopening writes](#verify-before-reopening-writes) to restore the route and validate live HTTPS before resuming normal producers.

   Use the production overlay for every secure ingestion upgrade or rollback. Keep the site hostname, Redis CIDR, and Secret configuration in the deployment checkout. If the rollback image predates authentication, withdraw the route and keep ingestion scaled to zero while rolling back other services. Restore ingestion with an authentication-capable release and run the boundary checks before reopening the route.

## Send telemetry

Set the client base URL to `https://<ingestion-host>` and keep certificate verification enabled. Send JSON to `POST /api/v1/events` with `Content-Type: application/json` and `Authorization: Bearer <token>`. Populate `tenantId` and `source` with the credential's assigned values. The gateway may submit for devices that it serves.

| Status | Meaning |
| --- | --- |
| 202 | Kafka accepted the raw event. |
| 400 | JSON or request validation failed. |
| 401 | Bearer credential missing or invalid. |
| 403 | The credential does not authorize the tenant and source. |
| 413 | The body exceeds 65,536 bytes, including when streamed. |
| 415 | Unsupported content encoding or media type. |
| 429 | Producer quota exhausted. Wait at least the number of seconds in `Retry-After`. |
| 503 | Quota decision or Kafka publishing is unavailable. Retry with backoff. During a Kafka outage this can take 10 to 20 seconds. |

Clients that decline JSON receive the same status and headers with an empty body for producer authorization and quota rejections.

The quota is 60 authenticated attempts per producer per 60-second window, starting at the first authenticated request that reaches the application. All replicas and overlapping credentials share it. The service charges quota before reading the body, validating JSON, or authorizing the event's tenant and source. Malformed or otherwise rejected authenticated requests therefore count, as do later Kafka failures. Requests rejected at the gateway or without valid credentials do not reach the producer quota. A Kafka failure can follow an ambiguous broker acknowledgment and can invoke the existing DLQ path. Security, validation, and quota rejections happen before any Kafka send.

## Rotate credentials and monitor

### Routine rotation (no suspected compromise)

Add the replacement digest for the same producer, update the Secret, and roll
the deployment. After every pod is Ready, verify both tokens, switch clients,
then remove the old digest and roll again. Verify the old token returns 401 and
the new token returns 202. The registry is loaded only at startup. A rolling
restart provides continuity, not immediate revocation.

### Emergency revocation

1. For a suspected compromise, start with [the write pause below](#pause-ingestion-writes).
   Withdraw the public route and stop internal producers; do not rely on a
   rolling restart or on the Secret update to revoke a token on live pods.
2. Remove the compromised digest in the authoritative secret store. Update the
   projected `ingestion-security` Secret and confirm the new registry revision is
   available before starting replacements. Keep at least one valid credential
   for the authorized validation producer. If that cannot be done safely, keep
   ingestion scaled to zero until a replacement has been provisioned.
3. Once all old pods are gone, apply the production overlay with the approved
   image and the new registry. Keep producers paused and the route absent
   through the rollout. Leave GitOps paused until its desired state matches the
   secure configuration. A replacement presenting stale registry data must
   remain isolated.
4. Run the [reopen gates](#verify-before-reopening-writes), including a 401
   check for the revoked token on every replacement. Resume only when they pass.

### Pause ingestion writes

Use this operator procedure for the first secure cutover, an emergency
revocation, or a production ingestion rollback. Confirm the cluster context and workload namespace with the
incident or change owner. Pause reconcilers that could recreate exposure, change
replica count, or restore a stale Secret.

- Withdraw the public `ingestion-https` route and confirm the legacy
  `ingestion-service-external` NodePort is absent.
- Pause internal producers and close their access at the site’s internal traffic
  gate. Cover the ClusterIP **and** any callers routed directly to pod IPs.
  Removing the HTTPS route alone does not stop internal traffic. If internal
  access cannot be gated separately, keep ingestion scaled to zero until a
  controlled validation window can be established.
- Delete the ingestion HPA, scale the Deployment to zero, and verify the workload
  selector returns no pods and its EndpointSlices have no serving backends.
  Run the following in the confirmed namespace. The operator needs permission
  to get the `ingressroutes.traefik.io` CRD to distinguish a missing
  CRD from a failed lookup. Continue only after the block succeeds.

  ```sh
  (
    set -e
    : "${WORKLOAD_NAMESPACE:?Set the confirmed ingestion namespace}"
    kubectl -n "$WORKLOAD_NAMESPACE" delete svc/ingestion-service-external --ignore-not-found
    route_crd=$(kubectl get crd ingressroutes.traefik.io --ignore-not-found -o name)
    if [ -n "$route_crd" ]; then
      kubectl -n "$WORKLOAD_NAMESPACE" delete ingressroutes.traefik.io/ingestion-https --ignore-not-found
    fi

    kubectl -n "$WORKLOAD_NAMESPACE" delete hpa/ingestion-service --ignore-not-found
    ingestion_deployment=$(kubectl -n "$WORKLOAD_NAMESPACE" get deployment/ingestion-service --ignore-not-found -o name)
    if [ -n "$ingestion_deployment" ]; then
      kubectl -n "$WORKLOAD_NAMESPACE" scale deployment/ingestion-service --replicas=0
    fi

    ingestion_pods=$(kubectl -n "$WORKLOAD_NAMESPACE" get pods -l app.kubernetes.io/name=ingestion-service -o name)
    if [ -n "$ingestion_pods" ]; then
      kubectl -n "$WORKLOAD_NAMESPACE" wait --for=delete pod -l app.kubernetes.io/name=ingestion-service --timeout=5m
    fi
    kubectl -n "$WORKLOAD_NAMESPACE" get pods -l app.kubernetes.io/name=ingestion-service
    kubectl -n "$WORKLOAD_NAMESPACE" get endpointslice -l kubernetes.io/service-name=ingestion-service
  )
  ```

Wait for all selected pods to terminate, including terminating pods, before
starting replacements. If any old process still serves or a reconciler restores
it, stop and keep both traffic paths closed.

### Verify before reopening writes

Check that all running ingestion pods belong to the approved replacement
rollout, are Ready, and use the approved image and current Secret revision.
While the public route and normal internal producers remain paused, use an
authorized private per-pod probe (for example a loopback-only port-forward)
with a valid-shaped telemetry request. On **every** replica, expect 401 for no
token and for an invalid token; during emergency revocation, also expect 401
for the revoked token. Verify a dedicated authorized canary can publish (202) via
the controlled internal path. Keep canary and revoked credentials out of logs,
recordings and shell history.

Before applying the route, confirm `Certificate/ingestion-tls` is Ready and
verify the backend NetworkPolicy checks below. If a check fails or an old
pod remains, keep writes paused and correct the deployment.

With normal producers still paused, apply the TLS option and body middleware,
then restore the route in the ingestion namespace.

```sh
: "${WORKLOAD_NAMESPACE:?Set the confirmed ingestion namespace}"
edge=infrastructure/kubernetes/overlays/ingestion-production/edge
kubectl -n "$WORKLOAD_NAMESPACE" apply -f "$edge/tls-option.yaml" -f "$edge/body-limit.yaml"
kubectl -n "$WORKLOAD_NAMESPACE" apply -f "$edge/route.yaml"
```

Connect to the public ingestion hostname with TLS verification enabled. Confirm
Traefik serves the expected leaf certificate from `Secret/ingestion-tls` and
that hostname and chain validation succeed. Send an authorized HTTPS canary
and verify it returns `202`. Resume normal internal and external producers
only after both checks pass. If either fails, withdraw the route again and keep
producers paused.

### Monitor

Check `Certificate/ingestion-tls` readiness and expiry, and verify on renewal that the live hostname presents the renewed certificate. Traefik watches the TLS Secret. For a controlled reissue, use `cmctl -n "$WORKLOAD_NAMESPACE" renew ingestion-tls`, wait for a new Certificate revision, and compare the publicly served certificate serial and expiry.

In Prometheus, use `pulsestream_ingestion_rejections_total` grouped by `reason`. Use Traefik's router request counter grouped by `code` for edge responses, including 413s. The ingestion service counts every rejection and emits at most one audit log per rejection reason and producer per minute per replica. Each emitted log includes the reason, status, and a trace ID when available. Once a caller is authenticated, it also names the tenant and source assigned to the credential, not the values claimed in the request. For a suspected compromise, use those to find the registry entries to revoke. Overlapping credentials for one producer share them, so revoke every digest listed for that producer. The dedicated Traefik gateway omits `401` access log entries. Monitor those responses in the gateway's router counters and the application's rejection counters and sampled audit logs. Traefik JSON access logs include status and router while omitting request headers and paths.

## Validate the deployment

`scripts/validate-observability-stack.ps1` and `scripts/validate-distributed-tracing.ps1` post one event each. Set `PULSESTREAM_INGESTION_TOKEN` to a validation producer's token and pass its `-TenantId` and `-Source`. Do not run `scripts/validate-autoscaling-behavior.ps1` for ingestion in production: the producer quota rejects its load. Use the development overlay, or a staging Deployment with `PULSESTREAM_INGESTION_SECURITY_RATELIMIT` raised.

Run `scripts/validate-network-policies.ps1 -Namespace <workload-namespace> -RedisCidr <configured-private-redis-cidr>` and `scripts/validate-prometheus-kubernetes.ps1 -WorkloadNamespace <workload-namespace>` with the production gateway deployed. After the route is open, run `scripts/validate-ingestion-external-access.ps1 -Production -Namespace <workload-namespace>` from outside the cluster. It checks trusted TLS, 401 without a token, that health, metrics and port 80 are not exposed, and that the development NodePort is absent. Add `-IncludeIngestTest` with a validation producer's token, tenant and source to publish one event. Use an isolated Kafka deployment or isolated raw and DLQ topics and a dedicated validation producer. Record the Kubernetes/CNI, Traefik, cert-manager, Redis and candidate image versions and the image digest, plus the results below.

- From outside the cluster, verify trusted TLS and hostname, port 80 closed and port 30081 unused. Verify GET health/metrics and POST to any other path are unrouted. Verify a cross-namespace pod outside the allowlist cannot reach the backend, and verify the deployment probes and Prometheus targets stay healthy.
- Capture latest Kafka offsets on **both** raw and DLQ topics using `kafka-get-offsets.sh --bootstrap-server <broker> --topic <topic> --time latest`. Try absent and invalid tokens, tenant and source mismatches, malformed JSON, an oversized fixed-length body, and an oversized streamed body. Check for 401, 403, 400 and 413. Repeat the unauthenticated probe inside the cluster against the ClusterIP. Confirm both topic offsets stay identical and confirm the expected audit categories without token or body material.
- Send a unique event through HTTPS with a valid token and check for 202 and the matching raw event. To validate replica sharing, alternate requests through private port-forwards to two distinct pods using the same validation producer, taking the first successful HTTPS call into account. Expect 60 accepted events in the window across all paths. Capture offsets at exhaustion, expect 429 from both pods and through the edge, then confirm no further raw or DLQ increments. Start this check in a fresh window, separate from the rejection checks above. In a separate fresh window, confirm an authenticated malformed body consumes quota without changing either offset. After expiry, confirm a new request succeeds. Repeat with a replacement token during credential overlap and confirm the same counter applies.
- In staging, interrupt Redis and verify a valid request receives 503 without a raw or DLQ increment. Restore Redis and check recovery. Verify certificate reissuance and credential removal before signing off on the target environment.

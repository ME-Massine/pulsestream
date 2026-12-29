# Issue #273 implementation handoff

Owner `@ME-Massine` · [Issue #273](https://github.com/ME-Massine/pulsestream/issues/273) · Branch `feature/273-secure-external-ingestion` · C-xx IDs unassigned.

## Outcome

The production overlay exposes the telemetry write endpoint over HTTPS through Traefik. Ingestion verifies producer bearer credentials, applies a shared Redis quota before parsing the request body, and checks the tenant and source before calling the Kafka publisher. The internal Service remains `ingestion-service:8081`. Development NodePort 30081 requires the development overlay. Accepted telemetry keeps the existing raw Kafka contract and HTTP 202 behavior. The ingestion Kafka delivery timeout defaults to 31 seconds to cover the producer's request timeout and linger. The HTTP publish wait remains five seconds.

The [production runbook](../../infrastructure/kubernetes/overlays/ingestion-production/README.md) covers issuer, Redis, credential provisioning, rollout, validation, and rotation. The production overlay expects the reviewed ingestion image digest, a configured DNS hostname and issuer, and the private Redis destination CIDR.

Shared files include the ingestion Deployment, NetworkPolicy and Prometheus configuration, Kubernetes schema validation, its PowerShell validator, the deployment/client documentation, and PROJECT_STATE. Joint review is required from ingestion, Kafka and event-contract, and platform and operations owners.

## Validation

| Check | Result |
| --- | --- |
| JDK 25 Maven `verify`, all three services | Passed with the existing JaCoCo floors |
| Strict kubeconform with pinned CRD schemas and rendered Helm and Kustomize resources | Passed, 59 resources |
| PowerShell 7 and Windows PowerShell 5.1 offline checks | Passed, 18 tests per edition |
| PowerShell cluster suite | Passed on a disposable Kubernetes 1.37 kind cluster |
| Docker Compose configuration and ingestion image build | Passed |
| Disposable-cluster HTTPS, authorization, Kafka offsets, shared quota and Redis failure | Passed |
| Certificate reissue and gateway reload | Passed with `cmctl renew` and a trusted self-signed fixture |
| Rejection counters and credential redaction | Passed on the gateway and application |
| Credential rotation and revocation | Both rolled replicas rejected the old token. The replacement produced one raw event. |
| Target-environment acceptance | Pending target cluster, public ACME DNS-01 issuer and load balancer, and NetworkPolicy enforcement |

The disposable run used Kubernetes 1.37.0 on kind, Traefik 3.8.0, cert-manager 1.21.3, Redis 8.12.0 over TLS, and Kafka 4.0.0. The local Docker manifest digest was `sha256:7b61fe54955a632f5df7a3dec1657a97d52dea7a2b6efc670207217d24beb7a4`. Both pods reported the same containerd import digest, `sha256:2edb2c6d6ad8cee9d9bc1c4c04333a371dd87e356ee760b13e1802cc56d20213`.

The HTTPS endpoint rejected unauthenticated, unauthorized, malformed, encoded and oversized requests with unchanged raw and DLQ offsets. An unauthenticated POST to the ClusterIP also returned 401. Sixty authorized requests across two replicas and overlapping credentials incremented the raw topic by 60 and left the DLQ offset unchanged. Further requests returned 429 with `Retry-After` on both replicas and through Traefik. The quota reset, and pausing Redis produced 503 with unchanged offsets. Ingestion recovered when Redis restarted.

The disposable cluster used private port forwarding for HTTPS and the default kind networking. The target cluster still requires public routing, ACME issuance, and an enforcement check from a workload outside the NetworkPolicy allowlist.

## PR #412 review follow-up

Production releases now apply the ingestion overlay for upgrades and supported rollbacks. First cutover pauses writes and drains the old backend before any replacement serves traffic. An older release without authentication leaves ingestion paused and the route withdrawn. Production validation checks the configured Redis CIDR and verifies the Prometheus scrape job and healthy targets for each Ready gateway replica.

The production overlay requires an explicit reviewed ingestion digest in the deployment checkout. Its checked-in image points to a reserved registry. The shared cutover procedure checks for the Traefik CRD before deleting the route. A missing CRD allows the cutover to continue, and a failed lookup stops the procedure.

The follow-up passed 19 offline tests on each PowerShell edition and strict schema validation for all five rendered production resources. Mocked cutover checks passed with Traefik installed, with the CRD absent, on a fresh install, and with a denied CRD lookup or missing workload namespace.

Production cutover, upgrades, and rollbacks scope workload and edge commands to the confirmed namespace. The reopening procedure checks certificate readiness and backend isolation before applying the route. Producers resume after the hostname serves the expected trusted certificate and an HTTPS canary returns 202.

Producer authorization and quota rejections preserve their status and headers for clients that decline JSON. Each ingestion replica counts every rejection and logs at most one per reason per minute. The dedicated Traefik gateway counts 401 responses in its router metrics and omits their per-request access logs.

Ingestion Maven `verify` passed all 40 tests and the coverage gates. New HTTP tests cover 403, 429, and 503 without a JSON response body and preserve `Retry-After` for 429. The audit test confirms two log entries for 1,001 counted invalid-credential rejections across two intervals. The PowerShell 7 offline suite passed all 19 tests. Mocked runbook execution confirmed the non-default namespace and live TLS check ordering. A local Traefik 3.8.0 run counted all 20 HTTP 401 responses, omitted their access logs, and logged the HTTP 413 control request.

The preceding PR head failed the telemetry-processor CodeQL job during Maven download. Hosted CI on the follow-up, target-environment acceptance, and joint review remain pending. [Failed CodeQL job](https://github.com/ME-Massine/pulsestream/actions/runs/49626617761/job/152836067432)

The quota now counts authenticated malformed and unauthorized requests that reach the application. Use a fresh window for the 60-valid-request deployment check. Target-environment acceptance remains pending; attach the load-balancer, public ACME and NetworkPolicy results before sign-off.

### Second review round

- **Fail closed.** Producer security is on unless `PULSESTREAM_INGESTION_SECURITY_ENABLED` is `false`. Only the development overlay, `spring-boot:run` and the container image check set that. Other local starts, such as from an IDE, must set it.
- **Rollback.** The full-rollback block saves the site settings outside the checkout, reapplies them to the restored release and stops before any apply if a step fails.
- **Release check.** `scripts/pin-production-ingestion-image.ps1` pins the production overlay from a release lock. `validate-release-manifests.ps1` checks the rendered overlay once it is pinned, and `-RequireProductionImage` rejects the placeholder.
- **Metrics.** `pulsestream_ingestion_requests_total` and the `/api/v1/events` series of `http_server_requests` now include 401, 429 and 503 responses from the security filter.
- **Kafka outage.** `max.block.ms` follows the publish timeout on both producers. The raw and DLQ attempts together take at most 20 seconds with the default timeout.
- **Audit logs.** Authenticated rejections name the credential's tenant and source and are limited per reason and producer.
- **Live scripts.** The observability, tracing and autoscaling scripts accept a token, tenant and source. The ingestion autoscaling run refuses a secured Deployment without a token and a configured quota.

- **External access check.** `validate-ingestion-external-access.ps1` checks the HTTPS route when the live Deployment enforces producer security, and the development NodePort otherwise. `-Production` refuses an unsecured Deployment. `validate-service-connectivity.ps1` uses it, so it no longer fails on a secured cluster or suggests the development overlay there.

Ingestion Maven `verify` passed 52 tests and the coverage gates on JDK 25. All 20 offline test files passed on PowerShell 7 and on Windows PowerShell 5.1. The documented rollback block passed in a disposable clone with `kubectl apply` stubbed. A locally built image without the security setting exited at startup, and with Kafka unreachable it returned 503 in about 10 seconds. The authenticated paths of the live scripts have not run against a cluster.

## Developer Git commands

```powershell
git status --short --branch
git diff --check
git add docs infrastructure scripts services/ingestion-service
git diff --cached --stat
git commit -m "fix(ingestion): fail closed and protect production rollbacks"
git push origin feature/273-secure-external-ingestion
```

PR review update:

> Ingestion now requires producer security unless it is explicitly disabled, so applying the base manifests cannot expose an unauthenticated API. The rollback procedure carries the site settings across, and a script pins the production image from the release lock and checks it. Boundary rejections appear in the request metrics, a Kafka outage returns 503 within the gateway limit, and audit logs name the producer. Live validation scripts accept a token, tenant and source. Hosted CI, target acceptance, and joint review remain pending.

## Draft PR body

> ## Summary
>
> Secure external telemetry ingestion through Traefik HTTPS, scoped producer bearer credentials, bounded request bodies, and a shared Redis quota. Keep the ingestion ClusterIP and move unauthenticated NodePort 30081 to the development overlay.
>
> ## Related Issue
>
> Closes #273. Owner @ME-Massine. C-xx IDs unassigned.
>
> ## Issue Requirements Covered
>
> HTTPS, producer authentication and authorization, body and rate limits, Kafka isolation on pre-publish rejections, security logs and metrics, and credential rotation.
>
> ## Changes
>
> Producer security is on by default. Local starts outside `spring-boot:run` must set `PULSESTREAM_INGESTION_SECURITY_ENABLED=false`. Production requires a DNS hostname, a ready TLS certificate, private TLS Redis, and a producer credential Secret. Clients migrate to HTTPS and send bearer credentials. Cutover removes the legacy NodePort. Shared files include ingestion and NetworkPolicy manifests, monitoring, CI validation, and deployment and client documentation.
>
> ## Testing
>
> See [the validation record](docs/implementation/issue-273-handoff.md#validation). Target-environment acceptance remains a release gate.
>
> ## Checklist
>
> - [ ] Required CI checks pass.
> - [ ] Target-environment acceptance evidence is attached.
> - [ ] Joint review is complete with ingestion, Kafka and event-contract, and platform and operations owners.

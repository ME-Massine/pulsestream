# Issue #273 implementation handoff

Owner `@ME-Massine` · [Issue #273](https://github.com/ME-Massine/pulsestream/issues/273) · Branch `feature/273-secure-external-ingestion` · C-xx IDs unassigned.

## Outcome

The production overlay exposes the telemetry write endpoint over HTTPS through Traefik. Ingestion verifies producer bearer credentials, checks the tenant and source, and applies a shared Redis quota before calling the Kafka publisher. The internal Service remains `ingestion-service:8081`. Development NodePort 30081 requires the development overlay. Accepted telemetry keeps the existing raw Kafka contract and HTTP 202 behavior. The ingestion Kafka delivery timeout defaults to 31 seconds to cover the producer's request timeout and linger. The HTTP publish wait remains five seconds.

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

`origin/main` includes #414. Preserve the processor and Kafka exporter scrape documentation and tests from #414 alongside the ingestion-edge job. In the NetworkPolicy README, retain #414's processor scrape allowance and the production overlay's restricted ingestion access and Redis destination. Re-run the PowerShell suites after reconciling these three files:

- `infrastructure/kubernetes/monitoring/README.md`
- `infrastructure/kubernetes/network-policies/README.md`
- `scripts/tests/test-prometheus-scrape-config.ps1`

Target-environment acceptance and joint review remain pending.

To publish the review fixes from the feature worktree after reviewing the diff:

```powershell
git diff --check
git add --all
git commit -m "fix(ingestion): preserve production security during releases"
git fetch origin main
git merge origin/main
# Resolve the listed files, then stage the resolutions.
git add infrastructure/kubernetes/monitoring/README.md infrastructure/kubernetes/network-policies/README.md scripts/tests/test-prometheus-scrape-config.ps1
git merge --continue
pwsh -File scripts/tests/run-all-tests.ps1 -Scope Offline
git push origin feature/273-secure-external-ingestion
```

PR review update:

> Production upgrade and rollback instructions preserve the ingestion security overlay. First cutover closes legacy access and drains the old backend before replacing it. The validators require Redis egress to the configured private CIDR and a healthy scrape for each Ready production gateway replica. Target acceptance and joint review are still pending.

## Developer Git commands

```powershell
git status --short
git diff --check
git add --all
git diff --cached --stat
git commit -m "feat(ingestion): secure external telemetry ingestion"
```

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
> Production requires a DNS hostname, a ready TLS certificate, private TLS Redis, and a producer credential Secret. Clients migrate to HTTPS and send bearer credentials. Cutover removes the legacy NodePort. Shared files include ingestion and NetworkPolicy manifests, monitoring, CI validation, and deployment and client documentation.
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

# Release path handoff

Owner: `@ME-Massine`.
Issue: none open covers this work; create one from the text below and use its number for `<N>`.
Branch: `fix/restore-release-path`, based on `origin/main` at `a599a9d`.
Related: #254, #273 (PR #412), #275 (PR #413), #278.

## Outcome

- Ingestion publishes again. Kafka client 4 defaults `linger.ms` to 5, which made the
  30-second delivery timeout invalid, so the first publish failed and every request
  returned 503 while the probes stayed green. Both producers now set `linger.ms` to 0
  unless configured, and cap `max.block.ms` at the publish timeout.
- `lz4-java` and `snappy-java` are raised to fixed versions. They were the four HIGH
  findings that blocked publication of the ingestion and processor images.
- Pull requests scan all three images with the publication settings.
- `kubectl apply -f <service>/`, as the release guide instructs, no longer replaces the
  database Secrets with placeholders or opens the plain HTTP NodePort.
- A new required check, **End-to-end pipeline**, deploys the committed manifests to
  kind and follows one event from the HTTP API to PostgreSQL. It also checks that
  NetworkPolicies are enforced and that the documented query role can read its tables.
- The rollback procedure no longer leaves old Secret templates and the NodePort in the
  checkout.

No event contract, database migration, or pinned image reference changes.

## Shared files and review

`ci.yml`, `release-promotion.yml`, the ruleset files, `release-and-promotion.md`,
`CONTRIBUTING.md`, `PROJECT_STATE.md`, and both service POMs. Joint review: ingestion
and platform owners.

PRs #412 and #413 will conflict, mainly in documentation, the Secret templates, and
`KafkaProducerConfiguration`. Merge this change first, then update them. The NodePort
file already uses the path chosen in #412. The end-to-end script must learn the
TLS listener and client credentials when #413 lands.

## Validation

| Check | Result |
| --- | --- |
| New producer tests before the fix | Failed: HTTP 503, `ConfigException` on the delivery timeout |
| Maven `verify`, ingestion, JDK 25 | Passed: 32 tests; 93.93% lines, 66.67% branches |
| Maven `verify`, processor, JDK 25 | Passed: 202 tests; 94.95% lines, 86.15% branches |
| Offline PowerShell suite, 7 and 5.1 | Passed |
| Cluster-dependent PowerShell tests, kind, PowerShell 7 | Passed |
| Trivy 0.70.0, publication settings | Ingestion and processor: 4 HIGH each before, 0 after; query: 0 |
| Image start and probe check | Passed for all three images |
| kubeconform 0.6.7, strict, Kubernetes 1.30.0 | Passed for the changed directories |
| End-to-end script on kind, Kubernetes 1.30.13, PowerShell 7 | Passed: 202, one row after 0.3 s, Secrets unchanged, policies enforced, query role can read |
| Same cluster, processor NetworkPolicy deleted | The probe the script uses connects, which the script rejects |
| Same cluster, grant on `event_classifications` revoked | The read the script uses fails |
| Ingestion image built from `a599a9d`, on kind | `/readyz` 200, event POST 503 |
| actionlint on the changed workflows | Passed |
| GitHub Actions, including the new job and scans | Not run |
| Publication, promotion, target cluster | Not run |

## Operating effects

- A newly disclosed HIGH or CRITICAL vulnerability with a fix now fails unrelated pull
  requests. Previously it blocked publication after merge.
- Ingestion waits at most 5 s for an unreachable broker on each topic, instead of up to
  60 s. If the broker is reachable but slow, a further 5 s can pass per topic.
- Existing clusters keep `ingestion-service-external` until it is deleted. Development
  clusters that need it apply the overlay file explicitly.
- The end-to-end job requests about 3.5 CPU and 7 GiB from its runner, and downloads
  from Docker Hub, quay.io, and GitHub. Promotion judges a check on its worst result, so
  a failed run of this job may block promotion of that commit even after a re-run.
- The live ruleset needs an administrator to add **End-to-end pipeline**. The
  live ruleset also lets the repository admin role bypass every rule, which the
  checked-in file does not show. Decide whether to keep that bypass before replacing
  the live ruleset with the file.
- No migration or rollout order. Rollback is a revert, which brings back the failing
  producer.

After merge: confirm a green **Publish images** run for all three services, then run
**Release promotion** with `dry_run` on.

## Git commands

Run these in the worktree of `fix/restore-release-path`, not in the main checkout.
Replace `<N>` first.

```powershell
Set-Location ../pulsestream-release-path   # from the main checkout
git branch --show-current                  # must print fix/restore-release-path
git diff --check
git add -- .github/rulesets/README.md .github/rulesets/main-branch-protection.json .github/workflows/ci.yml .github/workflows/release-promotion.yml
git add -- .gitignore CONTRIBUTING.md PROJECT_STATE.md docs/api/processed-telemetry.md docs/architecture/release-and-promotion.md docs/diagrams/kubernetes-deployment.md docs/implementation/release-path-handoff.md
git add -- infrastructure/kubernetes/examples infrastructure/kubernetes/overlays/ingestion-development infrastructure/kubernetes/ingestion-service infrastructure/kubernetes/query-service infrastructure/kubernetes/telemetry-processor
git add -- docs/security.md
git add -- scripts/validate-end-to-end.ps1 scripts/validate-ingestion-external-access.ps1 scripts/tests/test-applied-manifest-safety.ps1 scripts/tests/test-security-publishing.ps1
git add -- services/ingestion-service/pom.xml services/ingestion-service/src services/telemetry-processor/pom.xml
git diff --cached --stat
git commit -m "fix(release): restore ingestion publishing and the image release path (#<N>)"
git push -u origin fix/restore-release-path
```

## Issue text

Title: `[Bug]: main rejects every telemetry event and cannot publish images`

> Ingestion on `main` returns 503 for every event because Kafka client 4 rejects the
> producer configuration. Image publication has failed since 2026-10-10 on fixable HIGH
> vulnerabilities that pull requests do not scan for. The documented deploy and
> rollback commands also replace the database Secrets with placeholders.
>
> Done when: a valid event returns 202 and is stored on the committed manifests, checked
> by tests on every pull request; pull requests apply the publication scan; the
> documented apply set contains no Secret, placeholder, or NodePort.

## PR text

Title: `fix(release): restore ingestion publishing and the image release path`

```markdown
## Summary
Ingestion on `main` rejects every event, and the ingestion and processor images cannot be published. This restores both, and adds the checks that would have caught them.

## Related Issue
Closes #<N>

## Changes
- Set `linger.ms` to 0 and cap `max.block.ms` at the publish timeout for both ingestion producers
- Raise `lz4-java` to 1.11.4 and `snappy-java` to 1.1.10.13
- Scan all three images on pull requests with the publication settings
- Move the example Secrets and the NodePort out of the directories that operators apply, and test that they stay out
- Add the required check **End-to-end pipeline**: one event from the HTTP API to PostgreSQL on kind

## Testing
- Maven `verify` on JDK 25: ingestion 32 tests, processor 202 tests
- The new producer tests fail on the previous configuration with HTTP 503
- Offline PowerShell tests on 7 and 5.1; cluster tests on kind
- Trivy with the publication settings: 0 findings on all three images, 4 HIGH before on ingestion and processor
- End-to-end run on kind: 202 and one row after 0.3 s, with NetworkPolicies enforced; an image built from `main` returns 503

Operating effects, review needs, and follow-up steps: `docs/implementation/release-path-handoff.md`.

## Checklist
- [x] Code builds successfully
- [x] Tests pass
- [x] Documentation updated if needed
- [x] Linked issue is referenced
- [x] This PR stays within the issue scope
- [ ] Remote CI passes
- [ ] Joint review by ingestion and platform owners
- [ ] Live ruleset updated by an administrator
```

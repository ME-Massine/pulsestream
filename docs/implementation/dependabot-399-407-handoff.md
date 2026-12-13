# Dependabot PRs #399-#407 handoff

Owner: @ME-Massine. Prepared: 2026-11-29.
Branch: `chore/dependabot-updates-399-407`.
Base: `origin/main` at `3fda28ef3752a7f5d4ad7722abb846f6087c2740`, including #398.
Worktree: `C:/Github_Repos/pulsestream-dependabot-399-407`.

Preparation state: changes are local and uncommitted in the maintenance
worktree. The original worktree remains on `fix/271-replay-followups` with its
existing untracked files. The only remote action was rerunning the failed
artifact-download jobs on #400-#404. No commits, pushes, merges, publications,
comments or PR closures were performed. Publication and closure are developer
actions below.

## Outcome

Consolidate all nine open Dependabot proposals into one coordinated update:
Spring Boot 4.2.0 and OpenTelemetry instrumentation 2.34.0 for the services,
Maven 3.10.2 for wrappers and container builders, and Grafana 13.3.2 for the
local stack. Java 25 is retained under
[ADR 0006](../decisions/0006-java-25-runtime-baseline.md).

| PR | Area | Inspected head | Disposition |
| --- | --- | --- | --- |
| [#399](https://github.com/ME-Massine/pulsestream/pull/399) | Local Grafana | `3e8e6c286b4663f94d773f084e9dc5e042b0e2d1` | Apply 13.3.2; update the local stack README |
| [#400](https://github.com/ME-Massine/pulsestream/pull/400) | Ingestion | `be21d4c24a6f260532e6d2ed7b006a12122818a5` | Apply Spring Boot 4.2.0 |
| [#401](https://github.com/ME-Massine/pulsestream/pull/401) | Processor | `247b38933a4f0a0c32a786a122258a2ddecab37d` | Apply Spring Boot 4.2.0 |
| [#402](https://github.com/ME-Massine/pulsestream/pull/402) | Ingestion | `16c9df2e5b6c4fba219e5dc0a03c60fa17d6d5a1` | Apply OpenTelemetry instrumentation BOM 2.34.0 |
| [#403](https://github.com/ME-Massine/pulsestream/pull/403) | Query | `6620bd73799a66e2550d47b310c94ac530e8db30` | Apply Maven 3.10.2 to the wrapper and builder |
| [#404](https://github.com/ME-Massine/pulsestream/pull/404) | Processor | `6eff8c61959483021012e5a8072d51e5f4f3ac50` | Apply Maven 3.10.2 to the wrapper and builder |
| [#405](https://github.com/ME-Massine/pulsestream/pull/405) | Ingestion | `9ca72b416ccea65d9030e98287922590c220d300` | Apply Maven 3.10.2 to the wrapper and builder |
| [#406](https://github.com/ME-Massine/pulsestream/pull/406) | Query | `9f4fcbfbd5ba20baa499d8e63e064dada06806ef` | Apply Spring Boot 4.2.0 and restore `Problem.instance` |
| [#407](https://github.com/ME-Massine/pulsestream/pull/407) | Processor | `187e116b54eb6a56c893a7d9b4e2bcf71f0abd76` | Apply OpenTelemetry instrumentation BOM 2.34.0 |

Consolidation is required for three reasons. #403-#405 change only wrapper
properties, so applying them alone would leave container builders on Maven
3.10.1. #406 fails query-service verification on its own. Applying the Spring
Boot and OpenTelemetry proposals in one change keeps the managed OpenTelemetry
SDK and the instrumentation BOM on the same release.

### Spring Boot 4.2.0 and the query error contract

[Spring Boot 4.2.0](https://github.com/spring-projects/spring-boot/releases/tag/v4.2.0)
moves to Spring Framework 7.1.0, Spring Kafka 4.2.0, Micrometer 1.18.0 and the
OpenTelemetry SDK 1.68.0. In Spring Framework 7.0.x, `HttpEntityMethodProcessor`
and `RequestResponseBodyMethodProcessor` set an empty `ProblemDetail.instance`
from `HttpServletRequest.getRequestURI()`. Bytecode inspection of
`spring-webmvc` 7.0.10 and 7.1.0 confirms that 7.1.0 removed both calls. The
[7.1 reference](https://docs.spring.io/spring-framework/reference/7.1/web/webflux/ann-rest-exceptions.html)
states that `instance` is no longer set to the path, and Spring Boot 4.2.0 provides
no property to restore it.

The query API documents `instance` as a required `Problem` field in
`services/query-service/src/main/resources/static/openapi.yaml`. Under 4.2.0,
every 400, 401 and 503 query response omitted it, which is the
`PostgresQueryIntegrationTest` failure on #406. `QueryExceptionHandler.problem`
now sets `instance` from the request URI (path only, no query string), as Spring
Framework 7.0 did. `AnomalyController` reuses the same helper for its 503
response. The API contract, response fields, status codes, `no-store` caching
and the hidden database details are unchanged. Controller tests now assert
`instance` on every query problem response.

Ingestion and processor code returns no `ProblemDetail` bodies, so the change does
not affect them. Both pass their full test suites on 4.2.0.

### OpenTelemetry instrumentation 2.34.0

[Instrumentation 2.34.0](https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/tag/v2.34.0)
updates the OpenTelemetry SDK to 1.68.0, which matches the SDK managed by Spring
Boot 4.2.0. The packaged ingestion and processor jars resolve
`opentelemetry-api` and `opentelemetry-sdk` 1.68.0. The release lists no breaking
changes for the stable Spring Boot starter used by the services. Query-service
does not use the instrumentation BOM.

### Maven 3.10.2

[Maven 3.10.2](https://maven.apache.org/docs/3.10.2/release-notes.html) is a
bugfix release for 3.10.1 that includes Maven Resolver 2.0.26. The ZIP at
`https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.2/apache-maven-3.10.2-bin.zip`
was independently downloaded. It matched Dependabot's SHA-256 and the SHA-512
published on both Maven Central and `downloads.apache.org`:

```text
SHA-256 7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df
SHA-512 a24007fbf26eb885de8ba07c54fa05bb12e97082d16bfcd37283708b9db60232768435a0165ef0ed7c1309af843c11bf797f9959b9ca0a7343b055a165d8761c
```

All three wrapper property files and Dockerfiles now use the same version, URL and
SHA-256. The container build standard and ADR 0006 record the new version.

The `maven:3.10.2-eclipse-temurin-25` tag was published on 2026-11-23 (index
`sha256:fdb6138e3d3600784c9e5f540d34d89c5c7c6074f80f611abd2c6025d9b81ef7`).
The checksum-pinned bootstrap is retained so that wrappers and builders keep one
verified distribution and the `maven` image ignore rule remains valid. Moving
builders back to the official image is an option for the next coordinated
toolchain change; it is not part of this update.

### Grafana 13.3.2

[Grafana 13.3.2](https://github.com/grafana/grafana/releases/tag/v13.3.2) fixes
CVE-2026-107561 and CVE-2026-88960 and preserves folder identities in provisioning.
The local Compose stack and its README now use `grafana/grafana:13.3.2`, pulled
as `sha256:81556409ba48b2b922e0adb69a2511337d8ba7578f11962eefa6149a2d815101`.
Kubernetes keeps its separately reviewed, digest-pinned `grafana/grafana:13.1.3`.
The observability owner should confirm whether these advisories also require a
Kubernetes image update.

## Remote evidence

All nine PRs were open and mergeable when inspected, with no review threads.
#399, #405 and #407 passed CI, CodeQL, dependency review and PR issue alignment.

#400-#404 initially failed only `Repository sanity checks`, at
`actions/download-artifact` reporting `Artifact not found` immediately after a
successful upload of the same artifact. The failed jobs were rerun without changes
and passed, confirming a transient artifact-service failure.

#406 failed `Service verify (query-service)` on the missing `instance` described
above. These checks describe the original proposals; the consolidated change
requires its own GitHub checks and joint review.

| PR | CI run | Result |
| --- | --- | --- |
| #399 | [46167486558](https://github.com/ME-Massine/pulsestream/actions/runs/46167486558) | Passed |
| #400 | [46167496653](https://github.com/ME-Massine/pulsestream/actions/runs/46167496653) | Passed on rerun of the artifact failure |
| #401 | [46167501887](https://github.com/ME-Massine/pulsestream/actions/runs/46167501887) | Passed on rerun of the artifact failure |
| #402 | [46167504140](https://github.com/ME-Massine/pulsestream/actions/runs/46167504140) | Passed on rerun of the artifact failure |
| #403 | [46167507407](https://github.com/ME-Massine/pulsestream/actions/runs/46167507407) | Passed on rerun of the artifact failure |
| #404 | [46167519126](https://github.com/ME-Massine/pulsestream/actions/runs/46167519126) | Passed on rerun of the artifact failure |
| #405 | [46167516223](https://github.com/ME-Massine/pulsestream/actions/runs/46167516223) | Passed |
| #406 | [46167517652](https://github.com/ME-Massine/pulsestream/actions/runs/46167517652) | Failed: `Problem.instance` missing; fixed here |
| #407 | [46167527166](https://github.com/ME-Massine/pulsestream/actions/runs/46167527166) | Passed |

## Ownership, shared files and operating effects

Owner: @ME-Massine. IDs: #399-#407; prior toolchain changes #391 and #396.
C-xx IDs: none assigned. Contracts: ADR 0006 and the query `Problem` schema.

Shared files: the three service POMs, wrapper property files and Dockerfiles,
`QueryExceptionHandler`, `AnomalyController` and their controller tests, the
local Compose file and README, the container build standard, ADR 0006 and this
handoff. Joint review is pending with ingestion, processor and query owners for
the framework update, with the query owner for the error-contract fix, with the
observability owner for Grafana, and with CI/platform/security owners for
distribution integrity.

Operating effects:

- Wrappers download and verify Maven 3.10.2. Rebuild service images with BuildKit
  support for `ADD --checksum`; a checksum mismatch stops the build.
- Services run on Spring Boot 4.2.0 and the OpenTelemetry SDK 1.68.0. Runtime
  configuration, management endpoints, probes and image hardening are unchanged.
- Query problem responses keep their documented fields, including `instance`.
- Recreate the local `grafana` service. As documented in the local stack README,
  stop the service and back up the `grafana_data` volume first, because Grafana
  migrations cannot be rolled back by switching the image.

Database and event contracts, Flyway migrations, Kubernetes image pins, coverage
floors, Dependabot policy, workflow permissions and required check names are
unchanged.

## Validation

| Check | Result |
| --- | --- |
| Maven ZIP integrity | Passed: SHA-256 matches; SHA-512 matches Maven Central and `downloads.apache.org` |
| Wrapper/bootstrap alignment | Passed: all three URLs, checksums and versions match |
| Java 25 Maven `clean verify`, all services | Passed: ingestion 29, processor 199 and query 50 tests; no failures, errors or skips; all coverage gates enforced |
| Reproduction of #406 before the fix | Failed as expected: `No value at JSON path "$.instance"` |
| Resolved libraries | Passed: Spring Boot 4.2.0 and Spring MVC 7.1.0 in all jars; OpenTelemetry API/SDK 1.68.0 in ingestion and processor |
| Container builder tool versions | Passed: builder stage reports Maven 3.10.2 on Temurin 25.0.5 |
| Container build, non-root and deployed health probes, all services | Passed: all images built; deployed liveness/readiness and management health passed; processor applied migrations V1-V6 |
| Same-volume Grafana 13.3.1 to 13.3.2 upgrade | Passed: UI-created dashboard and both provisioned dashboards retained; database health `ok` |
| Grafana datasource validator | Passed on Windows PowerShell 5.1 and PowerShell 7.7.0 |
| Release manifest consistency | Passed on Windows PowerShell 5.1 and PowerShell 7.7.0 |
| Offline PowerShell checks | Passed on both editions: 56 parsed files and 18 regression files |
| Event contract unit tests and compatibility | Passed: nine tests; compatible with `origin/main` |
| PR issue-alignment policy | Passed: six Node tests |
| Compose configuration | Passed; resolves `grafana/grafana:13.3.2` |
| `git diff --check` | Passed |
| Consolidated GitHub CI and joint review | Pending |

Measured line/branch coverage: ingestion 90.48%/50.00%, processor
95.35%/86.22%, query 98.82%/97.50%. Floors are 85%/50%, 90%/70% and 30%/0%.

Application tests ran natively on Windows with Temurin 25.0.5.1 through the
updated wrappers; PostgreSQL tests used Testcontainers. Container validation ran
`scripts/validate-container-images.ps1 -Network bridge` as CI does, with the
isolated image prefix `pulsestream-dependabot-399-407` and temporary PostgreSQL
instances. The Grafana upgrade ran on an isolated network, volume and host port
with a disposable Prometheus. The developer's running local stack and its volumes
were not used. Validation containers, networks and volumes were removed. Logs
are under `$env:TEMP/pulsestream-dependabot-399-407-*`.

## Tracking issue text

Title: `Coordinate Spring Boot 4.2.0, Maven 3.10.2, OpenTelemetry 2.34.0 and Grafana 13.3.2 updates`.

<!-- issue-body-start -->
Address Dependabot PRs #399-#407 as one coordinated maintenance update.

Owner: @ME-Massine. C-xx IDs: none assigned. Contracts: ADR 0006 and the query
`Problem` schema. Related: #391 and #396.

Acceptance criteria:

- Upgrade all services to Spring Boot 4.2.0, and ingestion and processor to
  OpenTelemetry instrumentation 2.34.0, with an aligned OpenTelemetry SDK.
- Keep the documented query `Problem.instance` field, which Spring Framework 7.1
  no longer populates.
- Upgrade all wrappers and Docker builders to Maven 3.10.2 with one independently
  verified checksum, retaining Java 25.
- Upgrade local Grafana to 13.3.2 and retain existing `grafana_data` content.
- Pass service tests and coverage, container build/start/probe/non-root checks,
  Grafana upgrade checks and repository policy checks.

Evidence: `docs/implementation/dependabot-399-407-handoff.md`.
<!-- issue-body-end -->

## Copy-ready PR text

Title: `chore(deps): coordinate Spring Boot 4.2.0, Maven 3.10.2 and Grafana 13.3.2 updates`.

<!-- pr-body-start -->
## Summary

Apply all nine open Dependabot updates in one coordinated change: Spring Boot
4.2.0 and OpenTelemetry instrumentation 2.34.0 for the services, Maven 3.10.2 for
wrappers and container builders, and Grafana 13.3.2 for the local stack. Restore
the documented query `Problem.instance` field, which Spring Framework 7.1 no
longer populates.

Owner: @ME-Massine. C-xx IDs: none assigned. Contracts: ADR 0006 and the query
`Problem` schema.

## Related Issue

Closes #MAINTENANCE_ISSUE_NUMBER

Supersedes #399, #400, #401, #402, #403, #404, #405, #406 and #407. Related: #391
and #396.

## Issue Requirements Covered

- Spring Boot 4.2.0 in all services; OpenTelemetry instrumentation 2.34.0 aligned
  with the managed OpenTelemetry SDK 1.68.0.
- Query 400, 401 and 503 responses keep `instance`, as the OpenAPI contract requires.
- Maven 3.10.2 wrappers and builders share one verified SHA-256; Java 25 retained.
- Local Grafana 13.3.2 retains existing dashboards and datasource health.

## Changes

- POMs: Spring Boot parent 4.2.0; instrumentation BOM 2.34.0 for ingestion and processor.
- `QueryExceptionHandler.problem` sets `instance` from the request path;
  `AnomalyController` reuses it. Controller tests assert `instance`.
- Wrappers, Dockerfiles, the container build standard and ADR 0006 use Maven 3.10.2.
- Local Compose and README use Grafana 13.3.2.
- Evidence: `docs/implementation/dependabot-399-407-handoff.md`.

Shared files: three POMs, wrapper property files and Dockerfiles, query exception
handling and controller tests, local Compose and README, the container build
standard, ADR 0006 and the handoff.

Joint review by ingestion, processor, query, observability and CI/platform/security
owners is pending. Operating effects: rebuild service images with BuildKit
`ADD --checksum` support. Back up `grafana_data` before recreating local Grafana.
Database/event contracts, runtime configuration, Kubernetes image pins, coverage
floors and required CI contexts are unchanged. Kubernetes keeps Grafana 13.1.3;
the observability owner should confirm whether the 13.3.2 security fixes require
a Kubernetes image update.

## Testing

- Java 25 Maven `clean verify`: ingestion 29, processor 199 and query 50 tests;
  no failures, errors or skips, with all coverage gates enforced.
- The #406 query failure reproduces before the fix and passes after it.
- Maven ZIP SHA-256 and published SHA-512 match; wrappers and builders align.
- All three images build on Maven 3.10.2/Temurin 25.0.5 and pass non-root, deployed
  liveness/readiness and management-health checks; processor migrations V1-V6 applied.
- Same-volume Grafana 13.3.1 to 13.3.2 upgrade kept seeded and provisioned dashboards;
  datasource validation passed on PowerShell 5.1 and 7.7.
- Release manifests, offline PowerShell checks (56 parsed, 18 regression files) on
  both editions, event contracts, six Node policy tests, Compose and whitespace passed.
- #400-#404 pass after rerunning a transient artifact-download failure; #399, #405
  and #407 pass.

## Checklist

- [x] Code builds successfully
- [x] Tests pass
- [x] Documentation updated if needed
- [x] Linked issue is referenced
- [x] This PR stays within the issue scope
- [ ] Consolidated required GitHub checks pass
- [ ] Joint service, observability and CI/platform/security review complete
- [ ] Superseded Dependabot PRs closed after merge
<!-- pr-body-end -->

## Developer commands

Review the worktree and validation, then execute these commands. Check each
command's exit status before continuing. No publication has been performed.

```powershell
Set-Location C:/Github_Repos/pulsestream-dependabot-399-407
git diff --check
git diff --stat origin/main
git add services/ingestion-service/pom.xml services/ingestion-service/Dockerfile services/ingestion-service/.mvn/wrapper/maven-wrapper.properties services/telemetry-processor/pom.xml services/telemetry-processor/Dockerfile services/telemetry-processor/.mvn/wrapper/maven-wrapper.properties services/query-service/pom.xml services/query-service/Dockerfile services/query-service/.mvn/wrapper/maven-wrapper.properties services/query-service/src/main/java/com/pulsestream/query/exception/QueryExceptionHandler.java services/query-service/src/main/java/com/pulsestream/query/controller/AnomalyController.java services/query-service/src/test/java/com/pulsestream/query/controller/AnomalyControllerTest.java services/query-service/src/test/java/com/pulsestream/query/controller/ProcessedTelemetryControllerTest.java infrastructure/docker/docker-compose.yml infrastructure/docker/README.md docs/architecture/container-build-standard.md docs/decisions/0006-java-25-runtime-baseline.md docs/implementation/dependabot-399-407-handoff.md
git diff --cached
git commit -m "chore(deps): coordinate Spring Boot 4.2.0, Maven 3.10.2 and Grafana 13.3.2 updates"
git push -u origin chore/dependabot-updates-399-407

$handoffText = Get-Content docs/implementation/dependabot-399-407-handoff.md -Raw -Encoding UTF8
$issueBody = ($handoffText -split '<!-- issue-body-start -->', 2)[1]
$issueBody = ($issueBody -split '<!-- issue-body-end -->', 2)[0].Trim()
$issueBodyPath = Join-Path $env:TEMP 'pulsestream-dependabot-399-407-issue.md'
[IO.File]::WriteAllText($issueBodyPath, $issueBody, [Text.UTF8Encoding]::new($false))
$trackingIssueUrl = gh issue create --repo ME-Massine/pulsestream --assignee ME-Massine --title "Coordinate Spring Boot 4.2.0, Maven 3.10.2, OpenTelemetry 2.34.0 and Grafana 13.3.2 updates" --body-file $issueBodyPath
if ($LASTEXITCODE -ne 0) { throw 'Tracking issue creation failed' }
$trackingIssueNumber = ($trackingIssueUrl.Trim() -split '/')[-1]
if ($trackingIssueNumber -notmatch '^\d+$') { throw 'Expected a numeric tracking issue ID' }

$prBody = ($handoffText -split '<!-- pr-body-start -->', 2)[1]
$prBody = ($prBody -split '<!-- pr-body-end -->', 2)[0].Trim()
$prBody = $prBody.Replace('MAINTENANCE_ISSUE_NUMBER', $trackingIssueNumber)
$prBodyPath = Join-Path $env:TEMP 'pulsestream-dependabot-399-407-pr.md'
[IO.File]::WriteAllText($prBodyPath, $prBody, [Text.UTF8Encoding]::new($false))
gh pr create --repo ME-Massine/pulsestream --base main --head chore/dependabot-updates-399-407 --draft --title "chore(deps): coordinate Spring Boot 4.2.0, Maven 3.10.2 and Grafana 13.3.2 updates" --body-file $prBodyPath
if ($LASTEXITCODE -ne 0) { throw 'Draft PR creation failed' }
```

Request joint review after required checks pass, before merging. After the
consolidated PR merges and the updates are present on `main`, close any
superseded proposal Dependabot has not closed itself:

```powershell
$closureReason = 'Superseded by the coordinated dependency update on main. See docs/implementation/dependabot-399-407-handoff.md.'
foreach ($prNumber in 399, 400, 401, 402, 403, 404, 405, 406, 407) {
    $state = gh pr view $prNumber --repo ME-Massine/pulsestream --json state --jq .state
    if ($state -eq 'OPEN') {
        gh pr close $prNumber --repo ME-Massine/pulsestream --comment $closureReason
        if ($LASTEXITCODE -ne 0) { throw "Failed to close PR #$prNumber" }
    }
}
```

Recreate local Grafana after the merge, following the local stack README backup
procedure:

```powershell
Set-Location infrastructure/docker
docker compose stop grafana
docker run --rm -v pulsestream-local_grafana_data:/data:ro -v "${PWD}:/backup" alpine tar czf /backup/grafana-data.tgz -C /data .
docker compose up -d grafana
```

# Dependency updates #410 and #415–#418

Owner: @ME-Massine. Prepared: 2026-12-13. C-xx IDs: none assigned.
Worktree: `C:/Github_Repos/pulsestream-dependabot-410`.
Branch: `chore/dependabot-410-415-418`, based on #410 at
`80a4bbb65787d5ea392efd9b13063af94522e3ef`; main is `0e5d158`.
Changes are local and uncommitted. Publication, joint review and merge remain
developer actions. Existing checkouts and shared infrastructure are untouched.

## Outcome

| PR | Inspected head | Disposition |
| --- | --- | --- |
| #410 PostgreSQL 19 | `80a4bbb65787d5ea392efd9b13063af94522e3ef` | Retain image update; isolate the 19 volume and document migration |
| #415 ingestion Maven 3.10.3 | `6da38c1096b63f96753ca846f9ebe1c9125a9856` | Apply wrapper and matching builder update |
| #416 Grafana 13.4.0 | `e1b8ed6c84122b8804ab3ac9369c685da9d3b140` | Apply Compose and operating documentation update |
| #417 query Maven 3.10.3 | `1640057f5383780d78769da95a28cc6bd0eb5cab` | Apply wrapper and matching builder update |
| #418 processor Maven 3.10.3 | `0e8fe417afedfab0bccd310b448c3b56981d3d5f` | Apply wrapper and matching builder update |

PR #410 mounts `postgres18_data` under PostgreSQL 19. A major-version image switch
does not migrate the old cluster. Use a dedicated `postgres19_data` volume and the
Compose README's paused-writer dump/restore procedure. Retain the old volume and
protected backup until migration and the rollback window are complete.

PR #410 is authored by Dependabot. The existing PR issue-alignment workflow rejects
Dependabot PRs containing documentation or validation-script changes. This update
requires both, so publish a human-authored consolidation PR from this branch,
superseding #410 and #415–#418. Pushing these files to #410 would fail that required
check. The workflow and its file policy remain unchanged.

All wrappers, Docker builders, the container standard and ADR 0006 use Maven
3.10.3 while retaining Java 25. The independently downloaded ZIP matches the
proposals' SHA-256 and Maven Central's published SHA-512. Shared SHA-256:

```text
2de8fb0ea3128cf57d070602a2aa05821647943e1e09bd36f29eb1f7b2bd935d
```

Grafana release notes remove the deprecated annotation `alertId` parameter;
committed dashboards have no `alertId` references. Back up stopped Grafana data
before recreation and retain the backup for rollback.

References:
- [PostgreSQL 19 release notes](https://www.postgresql.org/docs/19/release-19.html)
- [Grafana 13.4.0 release notes](https://github.com/grafana/grafana/releases/tag/v13.4.0)
- [Maven 3.10.3 distribution](https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.3/)

## Ownership, shared files and operating effects

Joint review required from service owners and platform/operations, observability
and CI/security owners. Shared files: Compose and its README; all three wrappers
and Dockerfiles; container build standard; ADR 0006; container validator; this handoff.
Application code, database migration SQL, event contracts, coverage floors and
required CI contexts are unchanged. Kubernetes image pins are outside this update.

Operating effects: builders and wrappers download Maven 3.10.3; rebuild images.
PostgreSQL starts a new version-specific volume and requires explicit restore for
existing environments. Pause writers through migration and validation. After new
writes resume, rollback to the old volume requires reconciliation. Recreate
Grafana only after backup. No shared-stack rollout was performed.

## Validation

Java 25/Maven 3.10.3 `clean verify`: zero failures, errors or skips; all coverage gates pass.

| Service | Tests | Line coverage | Branch coverage |
| --- | --- | --- | --- |
| ingestion-service | 29 | 90.48% | 50.00% |
| telemetry-processor | 199 | 95.35% | 86.22% |
| query-service | 50 | 98.82% | 97.50% |

- All three service images build, run as non-root and pass deployed liveness,
  readiness and management-health checks against PostgreSQL 19. Processor startup
  applied Flyway V1–V6 successfully. The validator now accepts `-PostgresImage`
  while retaining PostgreSQL 16 as its default CI baseline.
- Isolated PostgreSQL 18→19 dump/restore retained the V1–V6 schema, seeded processed
  value, sequence position and read-only SELECT grants. Target reports 19.0 and
  `/var/lib/postgresql/19/docker`. Only expected bootstrap restore conflicts occurred.
  Flyway history creation is covered by processor image startup; the retained-data
  fixture applies SQL directly and does not simulate Flyway history restoration.
- Grafana 13.3.2→13.4.0 on the same isolated volume retained two provisioned dashboards
  and one UI-created dashboard. Database health and datasource `up` query passed on
  Windows PowerShell 5.1 and PowerShell 7.7.1.
- Both PowerShell editions parsed 56 files and passed 18 offline test files.
- Nine event-contract policy tests, six PR-policy tests, contract compatibility,
  release-manifest consistency, Compose configuration and whitespace checks passed.
- Wrapper/builder versions, URLs and SHA-256 pins agree; published ZIP SHA-512 matches.
- Temporary validation containers and volumes were removed. Validation images remain
  under `pulsestream-dependabot-410/*`; no shared-stack rollout was performed.

Original PR CI validates proposals separately. #418 CodeQL initially failed while
downloading Maven (`wget: Failed to fetch`), before analysis. Rerunning only failed
jobs passed on attempt 2 of run 49000194183. Other original service/container checks
passed. Consolidated remote CI and joint review remain required after publication.

Local logs: `%TEMP%/pulsestream-410-*`. Initial native Maven attempts encountered
Java 21 in an old JDK-25-named directory; final verification uses freshly downloaded
Temurin 25.0.5.1. Initial offline attempts lacked `OS=Windows_NT`; final suites set
that process variable and pass on both editions.

Repeatable checks (set `JAVA_HOME` to a verified Java 25 JDK first):

```powershell
foreach ($service in 'ingestion-service','telemetry-processor','query-service') {
    Push-Location "services/$service"
    ./mvnw.cmd -B -ntp clean verify
    $result = $LASTEXITCODE
    Pop-Location
    if ($result -ne 0) { throw "Verification failed: $service" }
}
./scripts/validate-container-images.ps1 -Network bridge -ImagePrefix pulsestream-dependabot-410 -PostgresImage postgres:19 -TimeoutSeconds 180
powershell -NoProfile -File scripts/tests/run-all-tests.ps1 -Scope Offline
pwsh -NoProfile -File scripts/tests/run-all-tests.ps1 -Scope Offline
docker compose -f infrastructure/docker/docker-compose.yml config --quiet
```

## Developer publication commands

Review before running. The branch already contains #410's original image commit.

```powershell
Set-Location C:/Github_Repos/pulsestream-dependabot-410
git diff --check
git diff origin/main
git add docs/architecture/container-build-standard.md docs/decisions/0006-java-25-runtime-baseline.md docs/implementation/dependabot-410-415-418-handoff.md infrastructure/docker/README.md infrastructure/docker/docker-compose.yml scripts/validate-container-images.ps1 services/ingestion-service/.mvn/wrapper/maven-wrapper.properties services/ingestion-service/Dockerfile services/telemetry-processor/.mvn/wrapper/maven-wrapper.properties services/telemetry-processor/Dockerfile services/query-service/.mvn/wrapper/maven-wrapper.properties services/query-service/Dockerfile
git diff --cached --check
git commit -m "chore(deps): coordinate PostgreSQL 19, Grafana 13.4.0 and Maven 3.10.3"
git push -u origin chore/dependabot-410-415-418

$text = Get-Content docs/implementation/dependabot-410-415-418-handoff.md -Raw -Encoding UTF8
$issueBody = [regex]::Match($text,'(?ms)^<!-- issue-start -->\r?\n(.*?)^<!-- issue-end -->').Groups[1].Value.Trim()
$issueFile = Join-Path $env:TEMP 'pulsestream-410-issue.md'
[IO.File]::WriteAllText($issueFile,$issueBody,[Text.UTF8Encoding]::new($false))
$issueUrl = gh issue create --title "Coordinate PostgreSQL 19, Grafana 13.4.0 and Maven 3.10.3 maintenance" --assignee ME-Massine --body-file $issueFile
if ($LASTEXITCODE -ne 0) { throw 'Issue creation failed' }
$issueNumber = ($issueUrl.Trim() -split '/')[-1]
if ($issueNumber -notmatch '^\d+$') { throw 'Invalid issue number' }
$body = [regex]::Match($text,'(?ms)^<!-- pr-start -->\r?\n(.*?)^<!-- pr-end -->').Groups[1].Value.Trim().Replace('TRACKING_ISSUE',$issueNumber)
$prFile = Join-Path $env:TEMP 'pulsestream-410-pr.md'
[IO.File]::WriteAllText($prFile,$body,[Text.UTF8Encoding]::new($false))
gh pr create --draft --base main --head chore/dependabot-410-415-418 --title "chore(deps): coordinate PostgreSQL 19, Grafana 13.4.0 and Maven 3.10.3" --body-file $prFile
```

After the consolidation passes required checks, receives joint review and merges,
close only proposals still open. Do not close them before merge:

```powershell
foreach ($number in 410,415,416,417,418) {
    $state = gh pr view $number --json state --jq .state
    if ($LASTEXITCODE -ne 0) { throw "Cannot read PR #$number" }
    if ($state -eq 'OPEN') {
        gh pr close $number --comment 'Superseded by the coordinated PostgreSQL 19, Grafana 13.4.0 and Maven 3.10.3 update on main.'
        if ($LASTEXITCODE -ne 0) { throw "Cannot close PR #$number" }
    }
}
```

## Copy-ready tracking issue

<!-- issue-start -->
Owner: @ME-Massine. IDs: #410, #415, #416, #417, #418. C-xx: none assigned.

Coordinate PostgreSQL 19, Grafana 13.4.0 and Maven 3.10.3 maintenance. Use a
major-specific PostgreSQL volume, document paused-writer migration and rollback,
and align all service wrappers and Java 25 builders with the verified ZIP.

Acceptance: service verification and coverage pass; target database migrations,
retained-data restore and readiness pass; Grafana retains dashboards and passes
datasource checks; required remote CI and joint service/platform review complete.
Retain old database volumes and protected backups until cutover approval.
<!-- issue-end -->

## Copy-ready PR body

<!-- pr-start -->
## Summary

PostgreSQL 19 requires explicit migration of existing local data. Isolate its
volume and document dump/restore and rollback while applying Grafana 13.4.0 and
aligning all wrappers and Java 25 builders on verified Maven 3.10.3.

Owner: @ME-Massine. IDs: #410 and #415–#418. C-xx: none assigned.
Contract: ADR 0006 and existing Flyway V1–V6.

## Related Issue

Closes #TRACKING_ISSUE

Supersedes #410, #415, #416, #417 and #418 after merge.

## Issue Requirements Covered

- Retain existing PostgreSQL volumes and verify migration to a new 19 volume.
- Upgrade Grafana and align wrapper/builder versions and distribution checksums.
- Validate coverage, target database migrations, retained data and datasource health.

## Changes

Shared files: Compose and README; three wrappers and Dockerfiles; container build
standard; ADR 0006; container validator; dependency handoff. Joint review required
from service, platform/operations, observability and CI/security owners.

Operating effects: rebuild images, pause writers for database migration, retain old
volumes and back up Grafana before recreation. Database/event contracts, Java 25,
Kubernetes pins and coverage floors remain unchanged.

## Testing

- Java 25/Maven 3.10.3 clean verify: ingestion 29, processor 199, query 50 tests;
  zero failures/errors/skips and all coverage gates passed.
- All images build, run non-root and pass health checks against PostgreSQL 19;
  processor Flyway V1–V6 applied successfully.
- PostgreSQL 18→19 dump/restore retained schema, seeded value, sequence and read grants.
- Same-volume Grafana upgrade retained three dashboards; datasource health/query passed.
- Both PowerShell editions pass parsing and all 18 offline test files. Contract,
  PR-policy, release-manifest, Compose and whitespace checks pass.
- Maven ZIP SHA-256 and published SHA-512 verified.

Evidence: `docs/implementation/dependabot-410-415-418-handoff.md`.
Consolidated GitHub checks and joint review remain pending.

## Checklist

- [x] Coordinated versions and verified distribution checksum
- [x] Database migration, backup and rollback guidance
- [x] Local service, image, retained-data and policy validation
- [ ] Consolidated required GitHub checks pass
- [ ] Joint owner review complete
- [ ] Superseded proposals closed after merge
<!-- pr-end -->

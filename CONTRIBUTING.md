## Workflow
1. Pick an issue from Ready
2. Create a feature branch
3. Open a draft PR early
4. Link the PR to the issue
5. Request review before merging

## Branch Naming
- feature/<name>
- fix/<name>
- chore/<name>
- docs/<name>

## Pull Requests
Every pull request must:
- link to an issue
- describe the change
- include testing notes
- update documentation when needed

Dependabot dependency updates use their generated release notes instead of the
human PR template and do not require a linked issue. PR issue alignment verifies
the Dependabot bot author, the source repository and every changed file against
the configured dependency manifest paths. It rejects empty diffs, file removals,
renames and changes outside those paths, and does not write a PR comment for bot
updates. Human and other bot PRs retain the template and issue requirements.
CI, dependency review, required approvals and resolved conversations still apply.
Run `node --test scripts/ci/test-pr-issue-alignment.cjs` to check this policy;
the repository sanity job also runs it.

## Continuous Integration

`.github/workflows/ci.yml` is the quality gate for pull requests into `main`
or `dev`. Push runs are limited to those long-lived branches so a feature
branch with an open pull request does not run the same workflow twice.

Runs are grouped by pull request with `cancel-in-progress`, so a newer commit
cancels the run it supersedes.

The workflow runs these checks:

- Repository file and directory sanity checks.
- Event schema compatibility against the PR base or previous push SHA, with
  regression tests for the compatibility policy. Service Maven tests validate
  schema meta-schemas, shared fixtures and actual Kafka publisher JSON values.
- Artifact upload/download compatibility, including exact provenance JSON content
  and extraction path, within the repository sanity check job.
- A Java 25 Maven `verify` matrix for `ingestion-service`,
  `telemetry-processor`, and `query-service`, with Maven dependency caching.
- PostgreSQL 16 migration/startup integration tests in the processor's normal
  Maven test lifecycle. Docker is required; unavailable Docker fails the tests.
- PostgreSQL 16 anomaly projection tests for atomic inserts, duplicates, replay
  updates and concurrent delivery in the processor's normal Maven test lifecycle.
- PostgreSQL/Kafka outbox recovery tests for atomic source receipts, detection
  state, projections and publication intents; delivery retries, ambiguous broker
  acknowledgements and source-offset recovery run in the processor test lifecycle.
- PostgreSQL 16 processed telemetry/anomaly query repository/API integration
  tests in the query service's normal Maven test lifecycle, including filters,
  tenant isolation, read-only grants and database health policy.
- JaCoCo reports and per-service non-regression coverage floors, uploaded as
  artifacts and summarized in the job output.
- All service Dockerfiles built and started through the existing container
  validation script, including non-root and health probes.
- A Trivy scan of each of those images with the settings that gate publication:
  a HIGH or CRITICAL vulnerability with an available fix fails the pull request.
- An end-to-end run on a disposable kind cluster: the committed manifests are
  applied as documented, and one event posted to the ingestion API must return
  202 and appear in PostgreSQL within 30 seconds.
- Docker Compose configuration validation.
- Strict Kubernetes schema validation, including Strimzi custom resources.
- PowerShell parsing and regression tests on PowerShell 7 and Windows
  PowerShell 5.1.
- Release-manifest consistency and exact image-digest runtime validation.

### Running the checks locally

Use JDK 25 for service builds. The Maven wrapper compiles its installer the first
time it downloads Maven, so that run needs a full JDK (`javac`), not only a JRE.
The download is verified against the pinned ZIP checksum.

```bash
# Compile, test, package, report coverage, and enforce the baseline
cd services/ingestion-service && ./mvnw verify

# Compose configuration
docker compose -f infrastructure/docker/docker-compose.yml config --quiet
```

Processor migration tests require a running Docker engine and pull PostgreSQL 16
through Testcontainers. See [database migrations](docs/architecture/database-migrations.md)
for startup, legacy-data adoption, and migration recovery.

```powershell
# Parse every script/module, then run each regression test in a child process
pwsh -File scripts/tests/run-all-tests.ps1
powershell -File scripts\tests\run-all-tests.ps1
```

Tests that use `kubectl` client-side serialization need API discovery and mark
themselves with a `# @requires-kube-api` comment near the top of the file.
`run-all-tests.ps1 -Scope` selects which half of the suite runs:

- `All` (default) runs everything. Without a reachable cluster the marked tests
  are skipped with a warning, so the suite still passes on a plain dev machine.
- `Offline` parses every script and runs only the tests that need no API
  server. CI runs this on PowerShell 7 and Windows PowerShell 5.1.
- `Cluster` runs only the marked tests and fails if `kubectl` cannot reach an
  API server. CI runs this on Linux against a disposable `kind` cluster,
  because Windows runners cannot run the Linux containers `kind` needs.

CI never uses the skip path: `Offline` and `Cluster` are separate required
jobs, so every test file runs in one of them.

### Event contract checks

For Kafka contract changes, follow [the contract evolution policy](contracts/README.md).
Run `python3 -m unittest discover -s scripts/ci -p test_event_contracts.py` and
`python3 scripts/ci/check-event-contracts.py --base-ref <base-commit>` from the
repository root, then Maven `verify` in both event-producing services. New major
schemas retain old schemas and fixtures. Repository sanity remains the required
CI context; no new branch-protection check name is introduced.

### Coverage baseline

Each service declares `jacoco.coverage.line.minimum` and
`jacoco.coverage.branch.minimum` in its POM. These are initial non-regression
floors measured from the existing tests, not aspirational targets. A change
that drops below a floor must add coverage or intentionally revise the baseline
with supporting test evidence.

### Required checks on `main`

The intended branch ruleset, required check contexts, and administrator apply
commands are in [.github/rulesets/README.md](.github/rulesets/README.md). The
ruleset also requires all review conversations to be resolved. If a CI job is
renamed, added, or removed, update
`.github/rulesets/main-branch-protection.json` in the same pull request and
re-apply the ruleset: a required check that never reports blocks every merge.

## Issue Types

- **Feature**: a meaningful platform capability or service-level increment
- **Task**: a concrete implementation step, usually under a feature
- **Bug**: a defect or incorrect behavior that needs fixing

## Replay classification (#271)

Authoritative event classifications and Flyway V6 now reconcile all replay
transitions. Processed/anomaly writers emit v2 UPSERT/RETRACT values on existing
topics; raw/DLQ contracts and published v1 fixtures remain available. Query readers
require V6 and SELECT on `platform.event_classifications`. See [the classification
contract](docs/architecture/replay-reclassification.md) for revisions, unresolved legacy conflicts, bounded
replay, consumer migration and the coordinated paused/drained cutover.

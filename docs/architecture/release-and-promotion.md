# Release and Container Image Promotion

Service images are published for every commit on `main`, and the Kubernetes
manifests that name them are edited separately. Nothing tied the two together,
so a manifest set could deploy `ingestion-service` built at one commit next to
`telemetry-processor` built at another, or name an image published before the
probes and ConfigMap keys that same manifest declares.

This document defines the workflow that closes that: what states an artifact
moves through, how a version is applied to an image that already exists, how
release manifests reference it, and how to upgrade and roll back.

The images promoted here are the ones published by
[Container Image Registry](container-image-registry.md), built to the
[Container Build Standard](container-build-standard.md), and proven runnable by
[Container Image Validation](container-image-validation.md).

Out of scope: publishing the first final PulseStream release, deploying to a
production cluster automatically, multi-environment GitOps reconciliation, and
supporting a second container registry.

---

## The unit that moves is a digest

A tag is a pointer and can be repointed. A digest names the bytes.

Everything below follows from one rule: **an image is built once, for one source
commit, and after that only its tags change.** Promotion never rebuilds — it
copies an existing registry manifest to a new tag with
`docker buildx imagetools create`, so the bytes an operator eventually runs are
the bytes CI tested.

This matters because the platform services are Java builds, which are not
byte-reproducible. Building the same commit twice produces two different
digests. If a release rebuilt, the version tag would name contents no check ever
ran against, and the approval the release represents would be for something
else.

---

## Artifact states

| State                | Tag                        | What it means                                                           | Who applies it                       |
| -------------------- | -------------------------- | ----------------------------------------------------------------------- | ------------------------------------ |
| **development**      | `sha-<short>`              | Built from one `main` commit. The workflow does not overwrite it, but promotion relies on recorded digests, not the tag. | `publish-images.yml`, on push to main |
| **release candidate**| `v<x>.<y>.<z>-rc.<n>`      | A development digest whose required checks all passed. Same digest.      | `release-promotion.yml`              |
| **released**         | `v<x>.<y>.<z>`             | A candidate accepted as the release. Same digest again.                  | `release-promotion.yml`              |

`latest` is not a state. It is a moving convenience pointer for local pulls,
moved onto the digest that was just published; no manifest may reference it.

A state is a property of a digest, not of a build. The same digest carries
`sha-a0ab2f8`, then `v0.7.0-rc.1`, then `v0.7.0`. Promotion adds a tag; it never
produces a new one to add the tag to.

---

## Version tag conventions

```
v<major>.<minor>.<patch>          released
v<major>.<minor>.<patch>-rc.<n>   release candidate for that version
```

Both are validated by `Test-SemanticVersionTag`
([scripts/lib/PulseStreamRelease.psm1](../../scripts/lib/PulseStreamRelease.psm1)),
and anything else is rejected rather than guessed at — the promotion workflow
reads the channel back off the tag to decide whether it is writing a candidate
or a release, so a tag that does not say which is not usable.

Rejected, with examples of why: `1.2.0` (no `v`), `v1.2` (no patch), `v1.2.0-rc`
(no candidate number), `v1.2.0-beta.1` (only `-rc.<n>` is a candidate),
`v01.2.0` (leading zero), `latest`.

---

## One commit, one digest per service

`publish-images.yml` builds each service once per `main` commit and tags it
`sha-<short>`.

If that tag already exists — a re-run of the workflow, or a workflow re-triggered
on the same commit — the existing image is **reused, not rebuilt**. Overwriting
it would repoint a tag a release may already have promoted, and give one commit
two digests for the same service. Reuse requires a verified publishing-workflow
signature with a signed annotation for the expected source commit, matching OCI
source/revision labels, and a fresh scan of the pinned digest. Existing unsigned
content fails closed and never receives a new signature. New images are scanned
locally before their commit tag is pushed; `latest` moves after SBOM attachment
and signing succeed. See [security operations](../security.md).

Each build records its digest in three places, so it can be found later without
guessing:

- the run's job summary,
- an `image-digest-<service>` artifact per service,
- an `image-digests` artifact holding the merged index for the commit.

After publication, the workflow pulls each exact `repository@digest` reference,
checks its configured non-root user, and probes `/livez`, `/readyz`, and the
management health path. It emits `validated-image-digests` only if every probe
passes. Promotion downloads that artifact from a successful publish run for the
selected commit, verifies its OCI revision label and publishing signature
including the signed source commit, and re-tags its digest
directly; it never resolves `sha-<short>` as promotion input.

Pull-request CI rehearses the same immutable-reference path against an
ephemeral local OCI registry. It builds each image with the selected commit's
OCI revision, resolves the registry digest, and runs the deployment probes
against `repository@digest`. This gives the PR a required exact-digest runtime
check without publishing unmerged work to GHCR; the GHCR publication job still
produces the authoritative digest artifact consumed by promotion on `main`.

The image also carries the commit in its own OCI labels:

```
org.opencontainers.image.source     https://github.com/<owner>/pulsestream
org.opencontainers.image.revision   <full 40-character commit>
org.opencontainers.image.version    sha-<short>
org.opencontainers.image.created    <build time>
```

---

## Promotion

Promotion runs from the Actions tab:
[`release-promotion.yml`](../../.github/workflows/release-promotion.yml),
`workflow_dispatch`, with a version, the full source commit, and a `dry_run`
switch that defaults to on. The workflow must be dispatched on the branch or
tag whose selected commit is that exact `source_commit`; the gate rejects an
input that differs from `GITHUB_SHA`, so the tested image set and manifest tree
cannot come from different commits.

It is split into two jobs so that a failed promotion cannot update the release
manifest as a matter of structure rather than step order:

```
gate                                   promote  (needs: gate)
  ├─ the version tag is valid            ├─ retrieve validated digest provenance per service
  ├─ the commit is 40 hex, exists,       ├─ preflight local, branch, and registry collisions
  │  and is an ancestor of main          ├─ write and validate the release set before tag writes
  └─ every required check passed         ├─ copy the digest to the version tag without changing it
     for that commit                     ├─ re-inspect the new tag; the digest must be unchanged
                                         ├─ repin every Deployment to the digest
                                         └─ open a pull request
```

`promote` does not exist as a runnable job unless `gate` succeeded, so no tag is
applied and no manifest is written for a commit that did not pass.

### What the gate requires

The required checks are listed in the workflow's `REQUIRED_CHECKS`. They include
the Java 25 verification matrix, infrastructure and manifest validation, the
all-service container build/start validation, the three `publish-images.yml`
jobs, and the published-image runtime validation for the source commit. A check
blocks promotion when it failed, when it is still running, when it was skipped,
and — the case that matters most — **when it produced no result at all**.

A workflow that was never triggered for a commit leaves no failure behind.
Reading "no failures" off such a commit is how an untested image gets a release
tag, so a required check with no record blocks exactly like a red one. A check
that reported twice (a re-run) is judged on its worst result: a green re-run does
not retire a failing run of the same check.

### Why it opens a pull request

`main` is protected and accepts reviewed changes only. Promotion therefore
proposes the new image references on a `release/<version>` branch and a human
approves them. That is the controlled process for changing a deployment image
reference — there is no other supported way for one to change.

The pull request runs the same **Release manifest consistency** check as any
other, which re-verifies the manifests against the lock that was just written.

Before a non-dry promotion changes the registry, it refuses an existing release
directory, release branch, or version tag whose digest differs from the tested
digest. An existing version tag with the exact tested digest is safe to reuse;
this makes retries after a partial registry operation idempotent without
silently repointing a release.

The retag commands use `--prefer-index=false`. This preserves a single-manifest
source as a single manifest; the default `imagetools create` behavior can wrap a
single source in a new index, changing the digest even when no layer is rebuilt.

---

## The release manifest set

A release is recorded under `infrastructure/kubernetes/releases/<version>/`:

| File                | Contents                                                          |
| ------------------- | ----------------------------------------------------------------- |
| `images.lock.json`  | The version, its state, the source commit, and one digest per service |
| `release-notes.md`  | The issue-scoped changes between the previous release and this one |

```json
{
  "version": "v0.7.0-rc.1",
  "state": "candidate",
  "commit": "a0ab2f8f8f56edcc77ed4d1fc9128fd1fd458649",
  "createdUtc": "2026-09-01T18:00:00Z",
  "promotedFrom": "sha-a0ab2f8",
  "promotionRun": "https://github.com/<owner>/pulsestream/actions/runs/<id>",
  "images": {
    "ingestion-service": {
      "repository": "ghcr.io/<owner>/pulsestream/ingestion-service",
      "digest": "sha256:<64 hex>",
      "tag": "v0.7.0-rc.1",
      "sourceTag": "sha-a0ab2f8",
      "reference": "ghcr.io/<owner>/pulsestream/ingestion-service:v0.7.0-rc.1@sha256:<64 hex>"
    }
  }
}
```

The Deployment manifests are repinned to the `reference` form:

```yaml
image: ghcr.io/<owner>/pulsestream/ingestion-service:v0.7.0-rc.1@sha256:<64 hex>
```

Both halves are there on purpose. Kubernetes resolves the digest and ignores the
tag, so the digest is what actually runs; the tag is for the person reading the
manifest, who otherwise has 64 hex characters and no idea which release they are
looking at. The consistency check requires them to agree.

The rewrite edits only the `image:` line. The manifests carry the reasoning for
their own settings in comments, and a parse-and-reserialize round trip would drop
all of it.

---

## Release notes

Notes are generated from the commits between the highest semantic-versioned
previous release's recorded
commit and this one — the previous release's *commit*, not a git tag, so the
range stays correct before the first `v*` tag exists and if a tag is ever moved.

Commits are grouped by their conventional-commit type and every `#<issue>` they
reference is linked. Every change in this repository lands through a pull request
that closes an issue
([pr-issue-alignment.yml](../../.github/workflows/pr-issue-alignment.yml)), so a
commit with no issue reference is reported rather than quietly omitted — it means
either a direct push or notes that do not describe the whole release. Pass
`-RequireIssueReferences` to make that a hard failure.

---

## Finding the source commit for a deployed image

Three routes, in the order they are usually needed.

**From a running pod.** The status carries the digest that was actually pulled,
which is the identity the lock is keyed by. Set `WORKLOAD_NAMESPACE` and `POD_NAME` to identify the deployed pod.

```bash
kubectl -n "$WORKLOAD_NAMESPACE" get pod "$POD_NAME" -o jsonpath='{.status.containerStatuses[0].imageID}'
```

**From the digest to the commit.** Look it up in the release lock:

```bash
grep -rl "<digest>" infrastructure/kubernetes/releases/
```

**From the image alone**, with no repository checkout — the commit is in the
image's own labels:

```bash
docker buildx imagetools inspect \
  ghcr.io/<owner>/pulsestream/query-service@<digest> \
  --format '{{json .Image.Config.Labels}}'
```

---

## Upgrading

Set `WORKLOAD_NAMESPACE` in the deployment shell to the confirmed namespace for the platform workloads. Use the same value for the release commands and the production ingestion runbook.

1. Pick the `main` commit to release and confirm its checks are green.
2. Run **Release promotion** with `dry_run` on. It resolves the digests, writes
   the lock and the notes, and prints them to the run summary without touching
   the registry. Read the summary.
3. Re-run with `dry_run` off. The version tag is applied to the tested digests
   and a `release/<version>` pull request is opened.
4. Review and merge that pull request. The manifests on `main` now reference the
   released digests.
5. Apply the manifest set. For a first secure cutover, follow the [ingestion runbook](../../infrastructure/kubernetes/overlays/ingestion-production/README.md) to drain the old backend first. For upgrades, retain the site settings and [pin the production image](../../infrastructure/kubernetes/overlays/ingestion-production/README.md#pin-the-production-image) with the script below, which also checks every platform image against the release lock. Set `RELEASE_VERSION` to the release being deployed. Stop if the script fails. This preserves the credential configuration and Redis access. Private development clusters use the ingestion-development overlay.

   ```bash
   : "${WORKLOAD_NAMESPACE:?Set the confirmed workload namespace}"
   pwsh -File scripts/pin-production-ingestion-image.ps1 -ReleaseVersion "${RELEASE_VERSION:?Set the release to deploy}" || exit 1
   kubectl -n "$WORKLOAD_NAMESPACE" apply -k infrastructure/kubernetes/overlays/ingestion-production
   kubectl -n "$WORKLOAD_NAMESPACE" apply -f infrastructure/kubernetes/telemetry-processor/
   kubectl -n "$WORKLOAD_NAMESPACE" apply -f infrastructure/kubernetes/query-service/
   kubectl -n "$WORKLOAD_NAMESPACE" rollout status deployment/ingestion-service
   kubectl -n "$WORKLOAD_NAMESPACE" rollout status deployment/telemetry-processor
   kubectl -n "$WORKLOAD_NAMESPACE" rollout status deployment/query-service
   ```

6. For a final release, tag the merge commit so the released manifests are
   reachable by version:

   ```bash
   git tag -a v0.7.0 -m "PulseStream v0.7.0" <merge commit>
   git push origin v0.7.0
   ```

   Tagging is deliberately manual and deliberately last: it marks a release
   whose manifests are already on `main`. Pushing a `v*` tag does **not** build
   or publish anything — `publish-images.yml` does not run on tags, because a
   build there would produce different contents under a version that was already
   approved.

A release candidate stops at step 4. That is what lets a candidate be prepared
and reviewed without publishing a final release.

---

## Rolling back

A rollback restores both halves of what was deployed: the image and the manifest
set that configured it. Restoring only the image leaves the previous release's
probes, resources and ConfigMap references pointed at it. Set `WORKLOAD_NAMESPACE`
to the confirmed namespace for the rollback commands and the ingestion runbook.

**Immediate, one service (except production ingestion)** — undoes the last
rollout for that Deployment:

```bash
: "${WORKLOAD_NAMESPACE:?Set the confirmed workload namespace}"
kubectl -n "$WORKLOAD_NAMESPACE" rollout undo deployment/query-service
kubectl -n "$WORKLOAD_NAMESPACE" rollout status deployment/query-service
```

**Production ingestion, whether rolled back alone or in a full release.** Do not
use the generic `rollout undo` procedure for ingestion; it can restore a ReplicaSet
without production authentication. First follow the [ingestion write-pause
procedure](../../infrastructure/kubernetes/overlays/ingestion-production/README.md#pause-ingestion-writes)
for both external and internal producers, and wait for every old ingestion pod to
exit. Restore only a reviewed authentication-capable digest using the previous
release's production overlay and current site settings, including the current
credential registry. Do not restore a historical registry that may contain
revoked credentials. Keep writes paused if the desired release does not support
authentication, even if the rollback for the other services succeeds.

For a full rollback to an authentication-capable release, restore that release's
manifests and carry the site settings across. Restoring the manifests replaces
the hostname, Redis CIDR and image pin with the committed placeholders, so the
block saves those settings first and stops before any apply if a step fails.

Set these variables, then run the block from the root of the deployment checkout:

- `SECURE_RELEASE`: the reviewed tag to roll back to.
- `CURRENT_RELEASE`: the tag or commit that the deployment checkout was taken
  from, before site settings were added. The settings are saved as the difference
  from it, whether or not they were committed.
- `SITE_PATCH`: an absolute path outside the checkout for the saved settings. The
  file must not exist yet, so a second attempt cannot overwrite a good copy.

```bash
(
  set -e
  : "${WORKLOAD_NAMESPACE:?Set the confirmed workload namespace}"
  : "${SECURE_RELEASE:?Set the reviewed rollback tag}"
  : "${CURRENT_RELEASE:?Set the revision the deployment checkout was taken from}"
  : "${SITE_PATCH:?Set an absolute path outside the checkout}"
  overlay=infrastructure/kubernetes/overlays/ingestion-production

  if [ -e "$SITE_PATCH" ]; then echo "$SITE_PATCH already exists" >&2; exit 1; fi
  git diff --no-ext-diff --no-color --binary "$CURRENT_RELEASE" -- "$overlay" > "$SITE_PATCH"
  if [ ! -s "$SITE_PATCH" ]; then echo "No site settings differ from $CURRENT_RELEASE" >&2; exit 1; fi

  git checkout "$SECURE_RELEASE" -- infrastructure/kubernetes/
  git apply --3way "$SITE_PATCH"
  pwsh -File scripts/pin-production-ingestion-image.ps1 -ReleaseVersion "$SECURE_RELEASE"

  kubectl -n "$WORKLOAD_NAMESPACE" apply -k infrastructure/kubernetes/overlays/ingestion-production
  kubectl -n "$WORKLOAD_NAMESPACE" apply -f infrastructure/kubernetes/telemetry-processor/
  kubectl -n "$WORKLOAD_NAMESPACE" apply -f infrastructure/kubernetes/query-service/
)
```

If `git apply` reports a conflict, nothing has been applied to the cluster.
Resolve the conflict markers in the overlay using the saved patch, then run the
pin script and the three apply commands.

For an ingestion-only rollback, run the same block without the processor and query
apply commands. For a full rollback to a release
without production authentication, apply only the processor and query manifests.
Keep the legacy NodePort absent and normal producers paused. Follow the
[reopen gates](../../infrastructure/kubernetes/overlays/ingestion-production/README.md#verify-before-reopening-writes)
to check every restored ingestion replica before restoring the public route.
After restoring the route, verify the live certificate and HTTPS canary before
resuming producers. If a live check fails, withdraw the route again.

After a full rollback, restore the working tree and its site settings
(`git checkout HEAD -- infrastructure/kubernetes/ && git apply --3way "$SITE_PATCH"`)
and open a pull request reverting the promotion, so `main` describes what is
actually running.

Both digests remain in the registry — a rollback needs nothing rebuilt, which is
the whole reason releases are pinned by digest.

---

## What CI enforces

The **Release manifest consistency** job in
[`ci.yml`](../../.github/workflows/ci.yml) runs
[`validate-release-manifests.ps1`](../../scripts/validate-release-manifests.ps1)
on every pull request. It needs no cluster and no registry: it compares committed
files with each other.

Before any release exists it requires that:

- no platform image is on `latest`, or on no tag at all,
- every platform image is on a `sha-<short>` build tag,
- **every service is on the same one** — a manifest set that names two commits is
  not deploying one tested build,
- every known service is referenced by some Deployment at its one canonical
  repository (a nested repository with the same final service name is rejected),
- no platform image is pinned only by digest, because a digest alone names no
  commit and without a lock nothing maps it back to source.

Once a release lock exists it requires that every platform Deployment is pinned
to that release's digest, from that release's repository, under that release's
tag. A manifest left on the previous release's digest is reported as stale.

Production ingestion takes its image from its overlay. The committed overlay is an
unpinned placeholder, which CI reports without failing. Once a deployment checkout
pins it, the same rules apply to it. `-RequireProductionImage` also rejects the
placeholder, and `pin-production-ingestion-image.ps1` always runs that check.

Third-party images (Grafana, Jaeger, the OpenTelemetry collector) are pinned by
their own manifests and are not this workflow's to promote.

The **Platform container images** job in `ci.yml` builds all three service
images, verifies their configured non-root users, starts each image with
external telemetry disabled, and probes `/livez`, `/readyz`, and the management
health path. The **Published image runtime validation** job repeats those probes
against the exact published digests and is the runtime evidence required by
promotion. The **Service verify** matrix also runs each standalone Maven
project's Maven `verify` lifecycle on Java 25, including tests and the JaCoCo
baseline; a Java setup check alone is not accepted as build or test evidence.

---

## Running the pieces by hand

Both scripts are the same ones the workflows call, so a hand-run behaves
identically to a promotion run. They are pure file operations — neither talks to
a registry.

```powershell
# What CI checks, against the working tree
./scripts/validate-release-manifests.ps1

# Against a specific release
./scripts/validate-release-manifests.ps1 -ReleaseVersion v0.7.0

# Pin production ingestion to a release and check the whole set, in a deployment checkout
./scripts/pin-production-ingestion-image.ps1 -ReleaseVersion v0.7.0

# Write a release manifest set from digests resolved elsewhere
./scripts/promote-release-manifests.ps1 `
    -Version v0.7.0-rc.1 `
    -Commit a0ab2f8f8f56edcc77ed4d1fc9128fd1fd458649 `
    -ImageDigest "ingestion-service=sha256:...", "telemetry-processor=sha256:...", "query-service=sha256:..."

# The rules themselves, with no cluster and no registry
./scripts/tests/test-release-promotion.ps1
```

`promote-release-manifests.ps1` re-runs the consistency check on what it wrote
before it exits, so a promotion that would leave the manifests and the lock
disagreeing fails there rather than on the pull request.

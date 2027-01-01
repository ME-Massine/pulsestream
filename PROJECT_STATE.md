# PulseStream — Project State

This document is the **authoritative source for the current engineering state and development progress of the PulseStream platform.** When `README.md`, `docs/roadmap.md`, and this file disagree, this file wins and the others should be reconciled to it.

PulseStream is a cloud-native event processing platform engineered for the ingestion, streaming, processing, and analysis of IoT telemetry events.

> **Reading the status labels.** This document distinguishes three levels of maturity:
>
> - **Implemented** — code and/or manifests are committed and covered by tests, but not yet validated end to end in a live target cluster.
> - **Validated** — behavior has been exercised and confirmed against a running environment, with evidence recorded in the repository.
> - **Planned** — designed and/or tracked by an issue, but not yet built.

---

### Progress Tracker

| Phase | Description | Status |
| :--- | :--- | :--- |
| **Phase 1** | Architecture and Design | ✅ Completed |
| **Phase 2** | Local Development Platform | ✅ Completed |
| **Phase 3** | Core Event Pipeline | ✅ Completed |
| **Phase 4** | Observability and Monitoring | ✅ Completed |
| **Phase 5** | Reliability and Resilience | ✅ Completed |
| **Phase 6** | Kubernetes Deployment | 🚧 Implemented — live validation pending |
| **Phase 7** | Production Readiness and Platform Hardening | ⏳ Planned — begins after Phase 6 validation |

---

# Current Phase

### Phase 6 — Kubernetes Deployment (Live Validation Pending)

Phases 1 through 5 delivered the telemetry platform's application, observability, and resilience capabilities. Phase 6 has added committed Kubernetes manifests for the application services, Kafka, and observability components. PostgreSQL must currently be supplied separately in Kubernetes.

Phase 6 implementation is not yet a completed deployment phase. Before Phase 7 may begin, its live target-cluster validation must demonstrate the entry criteria recorded in the Phase 7 parent issue (#254): the exact committed manifests deploy; all platform workloads using their committed image references become Ready; Kafka, PostgreSQL, and platform-service connectivity work end to end; external ingestion access works in the target environment; and network isolation, autoscaling, and Kubernetes observability are complete or explicitly re-scoped without unresolved deployment prerequisites.

After that gate is met, Phase 7 will turn the validated deployment into a **secure, operable, versioned, production-ready single-cluster release.** It will complete the read side (query APIs and anomaly persistence), strengthen distributed-processing correctness guarantees, introduce enforceable CI and supply-chain quality gates, secure ingestion and Kafka communication, and validate the platform under realistic load and failure conditions. Phase 7 work is tracked under the **Phase 7 — Production Readiness and Platform Hardening** milestone and the Phase 7 parent issue (#254).

---

# Completed Work

### Repository Foundation
The repository structure and engineering workflows are established: GitHub project boards, standardized issue and pull request templates, contribution guidelines, and CI workflows under the MIT license.

### Architecture Design (Phase 1)
The core architecture of PulseStream is fully defined and documented, including the platform overview, service boundary definitions, event schema specifications, and a C4 architecture model. Detailed documentation is available in:
*   [Architecture Documentation](docs/architecture/)
*   [System Diagrams](docs/diagrams/)
*   [Platform Overview](docs/platform-overview.md)
*   [Development Roadmap](docs/roadmap.md)

### Architecture Decision Records (ADRs)
Key architectural choices are formalized through ADRs:
*   **ADR 0001**: Selection of Apache Kafka as the primary event streaming backbone.
*   **ADR 0002**: Adoption of Spring Boot for building platform microservices.
*   **ADR 0003**: Utilization of PostgreSQL as the primary persistence layer for the MVP.
*   **ADR 0004**: Implementation of Docker Compose for local development prior to Kubernetes orchestration.
*   **ADR 0005**: Selection of the Strimzi operator for deploying Kafka on Kubernetes.

Detailed records are maintained in the [Decisions](docs/decisions/) directory.

### Local Development Platform (Phase 2)
A reproducible local platform environment is available. Developers can instantiate the entire infrastructure stack — Kafka (KRaft mode), PostgreSQL, Redis, Prometheus, Grafana, and Jaeger — with a single command:
```bash
docker compose up -d
```
The configuration is managed via [infrastructure/docker/docker-compose.yml](infrastructure/docker/docker-compose.yml).

### Core Event Pipeline (Phase 3)
*   `ingestion-service` with `POST /api/v1/events` and request validation.
*   Kafka producer configuration for publishing raw telemetry to `telemetry.events.raw`.
*   Versioned JSON Schema contracts for all four Kafka topics (#268), shared
    producer/consumer fixtures and a conservative Git-baseline compatibility gate
    in CI. Both DLQ producers emit the same JSON wrapper, including serialization
    fallback. See [event contracts](contracts/README.md). Live rollout remains pending.
*   `telemetry-processor` Kafka consumer for `telemetry.events.raw`.
*   Telemetry normalization and anomaly detection (threshold breach and sudden-deviation rules).
*   Deterministic stateful anomaly detection under horizontal scaling (#269),
    using tenant/device raw keys for ingestion and replay, bounded PostgreSQL
    state and offset-decision recovery, stream-time expiration and explicit
    configured units/thresholds. Local multi-partition integration tests cover
    scale-out, scale-in, restart, rebalances and crash recovery. See
    [the operating contract](docs/architecture/anomaly-detection.md). Coordinated
    producer-key cutover, live rollout and capacity validation remain pending.
*   Processed event publishing to `telemetry.events.processed`.
*   Anomaly event publishing to `telemetry.events.anomalies`.
*   Durable anomaly projections and tenant-scoped anomaly queries (#267), with
    atomic event-ID deduplication/replay updates, detection metadata, persistence
    metrics, device/severity/metric/time filters and bounded deterministic pages.
    See [the anomaly API and recovery contract](docs/api/anomalies.md). Authenticated
    tenant integration and live validation remain pending; cross-classification
    replay reconciliation is implemented in #271, with live rollout pending.
*   Recoverable PostgreSQL/Kafka delivery (#270): source receipts, detector state,
    projections and publication intents commit together; a partition-serialized
    dispatcher retries durable processed/anomaly/DLQ messages. Delivery remains
    at least once. See [the operating contract](docs/architecture/delivery-consistency.md).
    Coordinated rollout and live validation remain pending.
*   PostgreSQL persistence for normal processed telemetry in `platform.processed_telemetry`.
*   Tenant-scoped processed telemetry query API (#266), with device/time filters,
    bounded pagination, deterministic ordering, OpenAPI documentation and required
    PostgreSQL tests. Successful HTTP calls require a Phase 7 integration supplying
    an authenticated servlet principal; absent identities fail closed with 401.
    Database availability gates query readiness. See [the API contract](docs/api/processed-telemetry.md).
*   Version-controlled Flyway migrations owned by the telemetry processor (#265),
    applied at startup in local development and Kubernetes. V1 initializes empty
    databases and adopts compatible legacy telemetry/anomaly tables without
    deleting rows; PostgreSQL-backed tests cover restart and migration failures.
    See [database migrations](docs/architecture/database-migrations.md).

### Observability and Monitoring (Phase 4)
*   Telemetry pipeline metrics (#272) cover ingestion, committed processing,
    persistence, publication retries, DLQ, and replay. Compose and Strimzi Kafka
    exporters provide processor group lag. See the
    [metric contract and rollout](docs/architecture/pipeline-metrics.md).
*   Spring Boot actuator health and Prometheus metrics endpoints in both runtime services.
*   Prometheus scrape configuration for the local stack.
*   Version-controlled Grafana dashboards (`observability/grafana/dashboards/`) provisioned automatically in the local stack and deployed in-cluster.
*   Distributed tracing via OpenTelemetry instrumentation, exporting OTLP traces to Jaeger locally and to an OpenTelemetry Collector in Kubernetes.

### Reliability and Resilience (Phase 5)
*   Dead-letter routing to `telemetry.events.dlq` (`DeadLetterPublisher`, `DeadLetterEventConsumer`).
*   Event replay from the dead-letter topic via a management endpoint (`DlqReplayService`, `DlqReplayEndpoint`, `ReplayEventPublisher`) with bounded, snapshot-based replay sessions.
*   Kafka producer retries plus consumer failure isolation through dead-letter routing; replay failures keep the original DLQ record available for a later operator-triggered attempt.
*   Documented [event replay strategy](docs/architecture/event-replay-strategy.md).

### Kubernetes Deployment (Phase 6 — Implemented, Live Validation Pending)
Kubernetes manifests are committed under [infrastructure/kubernetes/](infrastructure/kubernetes/) for the application, streaming, and observability workloads:
*   Deployments, Services, and ConfigMaps for `ingestion-service`, `telemetry-processor`, and `query-service`; processor and query database credentials use separate Secrets.
*   Kafka on Kubernetes via the Strimzi operator (`KafkaNodePool`, `Kafka`, and `KafkaTopic` resources).
*   In-cluster observability: Prometheus, Grafana, an OpenTelemetry Collector, and Jaeger.
*   Horizontal Pod Autoscalers, including CPU-based and Prometheus-adapter custom-metrics autoscaling.
*   Network policies for service-to-service isolation.
*   Container build, image registry, and image validation standards.
*   PostgreSQL is a required external dependency; the repository does not yet contain a Kubernetes PostgreSQL workload or Service manifest.

These artifacts establish implementation coverage, not live-deployment acceptance. The Phase 6 validation gate described above remains open.

---

# Current Work

### Phase 6 — Live Deployment Validation
The objective of the current phase is to execute and record the validation required before Phase 7 can begin:

*   Deploy the exact committed Kubernetes manifests to the target cluster.
*   Confirm that all platform workloads using the committed image references become Ready.
*   Demonstrate end-to-end Kafka, PostgreSQL, and platform-service connectivity.
*   Verify external ingestion access in the target cluster environment.
*   Confirm that network isolation, autoscaling, and Kubernetes observability work, or explicitly re-scope any incomplete item.
*   Resolve any DNS, port, image, storage, and deployment-order prerequisites discovered by that run.

### Planned Phase 7 — Production Readiness and Platform Hardening
After Phase 6 validation completes, Phase 7 will deliver a secure, operable, versioned, production-ready release. Deliverables tracked under the Phase 7 milestone include:

*   **Engineering quality and release foundations** — complete CI quality gates for every component; automated dependency, secret, code, and container security checks; versioned release and container-image promotion workflow.
*   **Production data contracts and query capabilities** — version-controlled PostgreSQL schema migrations; a processed-telemetry query API; persisted and queryable anomaly projections; versioned event contracts with compatibility validation.
*   **Distributed processing correctness and scalability** — deterministic anomaly detection under horizontal scaling; PostgreSQL/Kafka delivery consistency; correct replay reclassification and projection consistency.
*   **Runtime observability, security, and operations** — secured external ingestion (TLS + authentication); secured Kafka client communication and production secret management; custom processing and consumer-lag metrics; SLOs, alerts, dashboards, and operational runbooks.
*   **Validation and release** — load, failure-recovery, and data-durability validation; publication of the first versioned PulseStream release.

**Target Outcome:**
```text
A clean environment can deploy a documented, versioned PulseStream release using one supported
workflow; a client can submit telemetry over an authenticated channel and query the resulting
normal or anomalous projection; and recovery, load, and durability tests pass with documented evidence.
```

---

# Remaining Validation and Platform Gaps

The Phase 6 live-deployment evidence required to begin Phase 7 is not yet recorded. The following Phase 7 capabilities are also not yet implemented:

*   Authenticated tenant principal integration and live rollout for the processed
    telemetry (#266) and anomaly (#267) APIs remain pending. Both query paths are
    implemented and fail closed without an authenticated tenant principal.
*   Cross-classification replay reconciliation (#271) is implemented; coordinated v2 rollout remains pending.
    PostgreSQL/Kafka outbox delivery (#270) is implemented; live rollout remains pending.
*   Coordinated tenant/device producer-key cutover and live validation for durable
    anomaly detection (#269) remain pending; implementation and local integration
    validation do not complete the Phase 6 deployment gate.
*   Authenticated and encrypted external ingestion — issue #273.
*   Secured Kafka client communication and production secret management — issue #275.
*   Device simulator tooling.
*   Missing-heartbeat anomaly detection.
*   End-to-end validation of the committed Kubernetes manifests against a live target cluster.
    CI applies them to a disposable kind cluster with images built from the same
    commit; that does not cover the target cluster or the pinned release images.

---

# Repository Structure

```text
docs/
├─ architecture/
├─ diagrams/
├─ decisions/
├─ platform-overview.md
└─ roadmap.md

infrastructure/
├─ docker/
└─ kubernetes/

observability/
└─ grafana/dashboards/

services/
├─ ingestion-service/
├─ telemetry-processor/
└─ query-service/
```

---

# Long-Term Vision

PulseStream is designed to serve as a reference implementation for modern distributed systems. The project demonstrates best practices in event-driven microservices, scalable streaming pipelines, cloud-native deployment patterns, and production-grade observability. It provides a practical framework for building resilient and scalable event-processing systems.

Replay classification (#271) now uses authoritative PostgreSQL state and v2
retractions/replacements. Unresolved legacy conflicts require selective replay.
See [the operating contract](docs/architecture/replay-reclassification.md).

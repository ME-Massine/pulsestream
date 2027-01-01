# Kubernetes Deployment Diagram

This diagram shows how PulseStream components are deployed inside a Kubernetes cluster. Manifests are committed under [`infrastructure/kubernetes/`](../../infrastructure/kubernetes/) for the platform services, Kafka (via the Strimzi operator), in-cluster observability, autoscaling, and network policies. PostgreSQL must currently be supplied separately, and full-platform end-to-end validation against a live target cluster is the outstanding Phase 6 exit gate before Phase 7 begins.

```mermaid
flowchart TB
    U[IoT Devices / Simulator] --> I[Ingestion NodePort, development clusters only]

    subgraph Kubernetes Cluster
        I --> S1[Ingestion Service Pod]
        S1 --> K1[(Kafka: telemetry.events.raw)]

        K1 --> S2[telemetry-processor Pod]
        S2 --> K2[(Kafka: telemetry.events.processed)]
        S2 --> K3[(Kafka: telemetry.events.anomalies)]
        S2 --> K4[(Kafka: telemetry.events.dlq)]

        K4 -->|operator-triggered replay listener| S2

        S2 --> DB[(PostgreSQL external prerequisite)]

        DB -->|processed telemetry reads| S3[Query Service Pod]
        S3 -->|tenant principal required| C[Clients / Dashboards]

        subgraph Observability
            P[Prometheus]
            G[Grafana]
            O[OpenTelemetry Collector]
            J[Jaeger]
        end

        S1 --> P
        S2 --> P

        S1 --> O
        S2 --> O

        P --> G
        O --> J
    end
```

**Notes:**

*   On development clusters, external telemetry can reach ingestion through an opt-in plain HTTP NodePort (`infrastructure/kubernetes/overlays/ingestion-development/service-nodeport.yaml`). The service manifests alone expose no external port. Ingress, TLS, and authentication remain planned.
*   Each service runs as one or more pods and scales independently; CPU-based and custom-metrics Horizontal Pod Autoscalers are committed.
*   Kafka is the asynchronous backbone inside the cluster, deployed via the Strimzi operator.
*   Network policies restrict service-to-service traffic to the required paths.
*   Prometheus and Grafana run in the `monitoring` namespace (`infrastructure/kubernetes/monitoring/`). Prometheus was deployed in #154, Grafana in #155, and the Prometheus datasource and dashboards were provisioned in #156.
*   OpenTelemetry tracing runs in the cluster. Services export spans to the collector in the `observability` namespace (#157), which forwards them to the in-cluster Jaeger backend deployed alongside it (#158). Both live in `infrastructure/kubernetes/observability/`.
*   The dead-letter topic (`telemetry.events.dlq`) captures failed events, which the telemetry processor can replay.
*   An externally supplied PostgreSQL workload provides durable storage for processed telemetry and anomalies. The `query-service` reads both projections using a separate read-only Secret and database-aware readiness (#266/#267); authenticated tenant integration remains pending. Anomaly queries require processor Flyway V2 and SELECT on `platform.anomalies`.

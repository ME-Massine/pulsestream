# Telemetry pipeline metrics

Issue [#272](https://github.com/ME-Massine/pulsestream/issues/272) exposes
the telemetry pipeline in Prometheus and the **Telemetry Pipeline** Grafana
dashboard. Counters reset on process restart. Aggregate rates across replicas
with `sum(rate(...))`, applying `rate` before aggregation.

| Prometheus metric | Type and unit | Labels and meaning |
| --- | --- | --- |
| `pulsestream_ingestion_requests_total` | Counter, requests | `outcome` is `accepted` for HTTP 202 after Kafka acknowledgment, `rejected` for client errors, or `failed` for server and publication errors. Includes requests rejected during JSON decoding or validation. |
| `pulsestream_raw_events_consumed_total` | Counter, records | Counts raw listener invocations, including redeliveries and replayed records. Deserialization failures occur before the listener. |
| `pulsestream_processing_duration_seconds` | Histogram, seconds | `outcome` is `normal`, `anomalous`, `duplicate`, `dlq`, or `failed`. Measures raw listener work through the database transaction, including rollback and durable DLQ routing. The buckets cover 5 ms to 5 s. Outbox delivery occurs asynchronously. |
| `pulsestream_events_processed_total` | Counter, revisions | `classification` is `normal` or `anomalous`. Counts committed revisions, including changed replays. Redelivery, unchanged replay, and projection-only repair create no revision. |
| `pulsestream_persistence_total` | Counter, transactions | `outcome` is `success` for committed raw delivery writes and `failure` for persistence errors, including commit errors. Successful writes include new source receipts, projection repairs, and durable DLQ enqueue. An already committed receipt produces no additional write. |
| `pulsestream_publications_total` | Counter, outbox outcomes | `destination` is `processed`, `anomaly`, `dlq`, or `other` for persisted destinations outside the current topic configuration. `outcome` is `success` after the delivery marker commits, `failure` on send failure or timeout, or `retry` when a row with a recorded failure is attempted again. Retries also contribute their send outcome. DLQ enqueue alone is a persistence event. |
| `pulsestream_replay_runs_total` | Counter, runs or start failures | `outcome` is `started`, `completed`, `failed`, `cancelled`, or `start_failed`. A captured empty boundary starts and completes immediately. Early idle termination and listener errors fail a run. Boundary snapshot errors increment `start_failed` before a run exists. Explicit stop cancels an active run. Busy starts and inactive stops produce no observations. |
| `pulsestream_replay_selected_records_total` | Counter, records | `outcome` is `attempted` before republishing a selected record or `published` after broker acknowledgment. Redelivery can create another attempt. A completed scan can have zero matches. |
| `kafka_consumergroup_lag` | Gauge, records | `consumergroup`, `topic`, and `partition` identify a Kafka backlog from committed offsets. The exporter can report lag for an inactive group. A partition without a usable committed offset can be absent or report a negative sentinel. Lag panels use nonnegative samples and preserve missing data. |

The existing anomaly persistence and outbox attempt, retry, failure, recovery
and backlog metrics remain available. Application labels use fixed values.
Prometheus adds target labels such as `job`, `namespace` and `pod` in Kubernetes.

## Collection and rollout

- Compose Prometheus scrapes ingestion on `host.docker.internal:8081/actuator/prometheus`,
  the processor on `host.docker.internal:8082/metrics`, and the exporter on
  `kafka-exporter:9308/metrics`. Start both Java services on the host and bring up
  the Compose stack, including topic initialization and the Kafka exporter.
- Kubernetes Prometheus discovers application pods and the Strimzi exporter
  pods. Deploy service images containing #272, reconcile the Kafka resource,
  apply the processor NetworkPolicy, upgrade Prometheus with the updated
  values, and apply the Grafana dashboard ConfigMap. The processor's
  read-only scrape path uses port 8082. Replay operations use loopback 9083.
- The group and topic defaults are `telemetry-processor` and `telemetry.events.raw`.
  When overriding them, update the anchored filters in the Kafka resource and
  Compose exporter command, and the selectors in both dashboard definitions.
  The cluster validator accepts `-ProcessorGroup` and `-RawTopic`.

## Verification

Check the **Targets** page for healthy app and exporter jobs. Send a valid
request and a malformed request to the ingestion API, then query
`pulsestream_ingestion_requests_total` and `pulsestream_raw_events_consumed_total`.
Send an out-of-range reading to exercise the anomaly path. Use the existing
DLQ and replay validation flows to observe committed DLQ publication and replay
run and record counters. Allow at least two scrapes before checking rate panels.

To verify lag in a disposable environment, first send traffic and wait for the
processor group to commit offsets. Stop the processor, send a second batch,
and wait for a scrape. Check that lag rises, then restart consumption and
check that it returns to zero.

```promql
sum(max by (partition) (
  kafka_consumergroup_lag{job="kafka-exporter",consumergroup="telemetry-processor",topic="telemetry.events.raw"} >= 0
))
```

## Scaling signals

Use the existing HTTP request-rate signal for the optional ingestion HPA.
Group lag is available to evaluate as a processor scaling signal. Benchmark
the target under #277 before deploying a lag HPA. The processor currently uses
CPU scaling. Pipeline counters, latency, and replay metrics are diagnostic.

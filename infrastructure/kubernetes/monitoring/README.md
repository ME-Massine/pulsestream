# In-cluster Prometheus

Cluster-level metrics collection for the platform services (#154).

| File | Purpose |
| --- | --- |
| `prometheus-values.yaml` | Helm values for the `prometheus-community/prometheus` chart: what runs, and the complete set of scrape targets. |

Prometheus is installed as an add-on from a chart rather than vendored as raw manifests, matching how `metrics-server`, the Strimzi operator and `prometheus-adapter` are handled in this repository. Only the values file is version-controlled; the chart is fetched at install time.

This is the **cluster** path. The Compose stack keeps its own Prometheus (`infrastructure/docker/prometheus/prometheus.yml`, validated by `scripts/validate-prometheus-metrics.ps1`), which is the local-development path. Its static host targets produce no `namespace`/`pod` labels, so it is unusable in a cluster — the configuration here uses pod discovery for that reason.

## Install

```bash
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm repo update

helm upgrade --install prometheus prometheus-community/prometheus \
  --namespace monitoring --create-namespace \
  --values infrastructure/kubernetes/monitoring/prometheus-values.yaml
```

The release name and namespace are **not** free choices. `prometheus` in `monitoring` produces the Service `prometheus-server.monitoring.svc`, which is the URL [`../autoscaling/prometheus-adapter-values.yaml`](../autoscaling/prometheus-adapter-values.yaml) already points at. Renaming either fails silently: the adapter keeps running and every custom metric turns into `<unknown>`. Change both together if you must change one.

## What is scraped

| Job | Target | Why |
| --- | --- | --- |
| `prometheus` | Prometheus' own `/metrics` | Proves the server is collecting even when no platform workload is deployed. |
| `ingestion-service` | `/actuator/prometheus` on every `ingestion-service` pod, port `http` (8081) | Service metrics, and the source of the `http_requests_per_second` custom metric (#152). |
| `query-service` | `/actuator/prometheus` on every `query-service` pod, port `http` (8083) | Service metrics. |
| `ingestion-edge` | Private `metrics` port on the dedicated Traefik release in `ingress-system` | HTTPS router request counters, including edge rejections, when the production gateway is deployed. |
| `telemetry-processor` | `/metrics` on every processor pod, port `http` (8082) | Processing, persistence, publication and replay metrics. |
| `kafka-exporter` | `/metrics` on the Strimzi exporter pod, port `tcp-prometheus` (9404) | Committed-offset lag by partition for the processor's raw group. |

Service jobs use `kubernetes_sd_configs` with `role: pod` rather than a static or Service target: one target per replica, and each series carries `namespace` and `pod`. Those two labels are what `prometheus-adapter` maps a metric onto a pod with — a Service target would load-balance across replicas and produce one anonymous series that the adapter cannot use.

The chart's own default jobs (API server, kubelet, cAdvisor, annotation-driven pod and endpoint discovery) are disabled key by key in the values file. Nothing in this repository consumes them, and `scrapeConfigs` is a map that Helm merges rather than replaces, so a default left un-disabled would silently stay enabled.

The processor serves read-only metrics on `8082/metrics`. The
`dlqreplay` actuator endpoint uses its separate loopback management port.
The processor NetworkPolicy admits the Helm Prometheus server's labelled
pods in `monitoring` to the main port.

### NetworkPolicies and an enforcing CNI

The ingestion base policy admits the Prometheus server pods in `monitoring` on the `http` port. The private Traefik metrics port is discovered directly on gateway pods and is outside the HTTPS LoadBalancer Service.

`query-service` admits its `http` port from the same namespace, plus one narrowly-scoped exception for this Prometheus: [`../network-policies/query-service.yaml`](../network-policies/query-service.yaml) carries an ingress rule admitting only pods in the `monitoring` namespace that also carry the chart's own server-pod labels (`app.kubernetes.io/name=prometheus`, `app.kubernetes.io/component=server`, `app.kubernetes.io/instance=prometheus` - verified against `helm template` for `prometheus-community/prometheus` 29.27.0). That rule is what lets a Prometheus installed as documented above scrape `query-service` on a cluster whose CNI enforces NetworkPolicy (Calico, Cilium); it does not admit any other pod placed in `monitoring`. kind v0.31.0 includes NetworkPolicy enforcement.

Renaming the release or moving it to another namespace breaks this the same way it breaks `prometheus.url` above: the peer labels or the namespace name would no longer match, and `query-service`'s targets would go back to a connection error on an enforcing CNI. Keep the three identifiers (release `prometheus`, namespace `monitoring`, and the chart's own server-pod labels) in sync with [`../network-policies/query-service.yaml`](../network-policies/query-service.yaml) if you change any of them.

## Validate

```bash
# Send telemetry first so the processor has committed offsets.
pwsh ./scripts/validate-prometheus-kubernetes.ps1
```

Checks, in order, that the server is running with its Service, that the **applied** scrape configuration has the documented shape, that Prometheus answers queries, that every job has healthy targets, that the service jobs produce `jvm_info` series carrying `namespace` and `pod`, and that the exporter reports group lag by partition. It reaches Prometheus through the API server's Service proxy, so nothing has to be exposed and no port-forward is left running.

By hand:

```bash
kubectl get pods --namespace monitoring
kubectl port-forward --namespace monitoring svc/prometheus-server 9090:80
```

then `http://localhost:9090` — Status → Targets should list every job as `UP`, and:

```
up{job="ingestion-service"}
jvm_info{job="ingestion-service"}
```

should both return a series per Ready pod, each with `namespace` and `pod` labels.

An empty result with a healthy target usually means the scrape reached something other than `/actuator/prometheus`. A missing target means no pod carries `app.kubernetes.io/name=<service>` — deploy the service first. A target in error against `query-service` on an enforcing CNI is the NetworkPolicy case above.

## Validation without a cluster

```bash
pwsh ./scripts/tests/test-prometheus-scrape-config.ps1
```

Reads `prometheus-values.yaml`, projects it onto the shape the chart renders, and asserts the same thing the cluster validator asserts about the applied ConfigMap — the job set, the metrics path, pod discovery, and the `namespace`/`pod` relabel rules. No cluster, no `kubectl`, no Helm, no network.

## Retention and storage

`persistentVolume` is disabled: on a dev cluster with no default StorageClass the pod would stay `Pending` forever waiting for a volume to bind, which is a worse failure than losing history on a restart. Retention is 24h, and the data lives in the pod. Autoscaling decisions and the validation queries above read minutes of data, so this is sufficient for what consumes the metrics today — enable persistence before treating this instance as a source of historical truth.

## Out of scope

Alertmanager, alert rules, Grafana dashboards and any tracing backend. The chart's Alertmanager, Pushgateway, node-exporter and kube-state-metrics sub-charts are all disabled here.

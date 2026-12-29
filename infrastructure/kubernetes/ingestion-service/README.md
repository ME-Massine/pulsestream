# Ingestion on Kubernetes

The base deploys the ingestion workload, ConfigMap, HPA, internal `ingestion-service:8081` ClusterIP and NetworkPolicy. The development and production overlays select the exposure mode.

Apply an overlay, never this directory. The service requires producer security unless `PULSESTREAM_INGESTION_SECURITY_ENABLED` is exactly `false`, and only the development overlay sets that. The base supplies no credentials, so its pods refuse to start instead of serving unauthenticated requests. Images built before producer security ignore the setting. Never deploy one behind the production route.

- **Private development cluster.** Run `kubectl apply -k infrastructure/kubernetes/overlays/ingestion-development` to enable the unauthenticated HTTP NodePort on port 30081. Validate it with `scripts/validate-ingestion-external-access.ps1` and pass `-DevelopmentNodePort` to `scripts/validate-network-policies.ps1`. For local access without a NodePort, use `kubectl port-forward svc/ingestion-service 8081:8081`.
- **Production.** Follow the [secure ingestion runbook](../overlays/ingestion-production/README.md). Validate it with `scripts/validate-ingestion-external-access.ps1 -Production`. Producer authentication is enforced on the production ClusterIP as well as through the gateway. The external route accepts only `POST /api/v1/events` over HTTPS. Health and metrics use the ClusterIP and pod endpoints.

## Finding the development node address

The node IP depends on how the cluster runs:

```bash
# Any cluster: the address kubelet reports for each node.
kubectl get nodes -o wide

# minikube
minikube ip

# Docker Desktop / k3d / a single-node cluster on this machine
# The node port is published on the host, so localhost works.
```

`kind` is the exception: its nodes are containers on a private Docker network, so `30081` is not published on the host unless the cluster was created with a matching `extraPortMappings` entry. Without that, use a port-forward for local access:

```bash
kubectl port-forward service/ingestion-service-external 8081:8081
```

## Verifying development access

Send a request from outside the cluster. The readiness endpoint confirms reachability:

```bash
curl -i http://<node-ip>:30081/readyz
# HTTP/1.1 200 OK
```

Routing to the ingest endpoint is confirmed by posting an event:

```bash
curl -i -X POST http://<node-ip>:30081/api/v1/events \
  -H 'Content-Type: application/json' \
  -d '{
    "eventId": "evt_ext_probe",
    "tenantId": "factory_01",
    "eventType": "telemetry.reading",
    "timestamp": "2026-03-15T12:05:21Z",
    "source": "sensor_gateway",
    "version": "1.0",
    "payload": {
      "deviceId": "sensor_1042",
      "deviceType": "temperature-sensor",
      "metric": "temperature",
      "value": 28.4,
      "unit": "C",
      "location": "zone-a"
    }
  }'
# HTTP/1.1 202 Accepted
```

A `202` means the request reached `TelemetryController` and the event was published to Kafka. A `400` means the request was routed correctly but the body failed validation — also proof that routing works, without producing a record.

The scripted equivalent of both checks is:

```powershell
pwsh ./scripts/validate-ingestion-external-access.ps1
```

## Autoscaling

`hpa.yaml` applies a `HorizontalPodAutoscaler` targeting the `ingestion-service` Deployment: CPU utilization against the pod's `250m` request, a 70% target, and a 2-6 replica range. The full reasoning behind these numbers lives in [`docs/architecture/autoscaling-strategy.md`](../../../docs/architecture/autoscaling-strategy.md).

The HPA reads from the `metrics.k8s.io` API, so `metrics-server` must be installed and healthy in the cluster first, or the HPA reports `unknown` for its current metric and never scales:

```bash
kubectl top pods -l app.kubernetes.io/name=ingestion-service
```

Watch scaling behavior with:

```bash
kubectl get hpa ingestion-service --watch
```

A recorded run of that watch — the HPA reading a real CPU metric, scaling `ingestion-service` from 2 to 6 replicas under load, and returning to 2 after the load stops and the 300s stabilization window passes — is in [`hpa-runtime-verification.md`](hpa-runtime-verification.md).

### Scaling on request rate as well as CPU

[`../autoscaling/ingestion-service-hpa-custom-metrics.yaml`](../autoscaling/ingestion-service-hpa-custom-metrics.yaml) is an **alternative** to `hpa.yaml`: the same HPA object, with the same target, bounds and behavior windows, plus a second metric — request rate per replica, served from `custom.metrics.k8s.io` by prometheus-adapter (#152). Applying it replaces the CPU-only spec in place. Reapplying an ingestion overlay restores the CPU-only HPA.

It needs an in-cluster Prometheus and the adapter installed first; applying it without them leaves the HPA reporting `<unknown>` for the rate metric, which blocks scale-down. The install, verification and rollback steps are in [`../autoscaling/README.md`](../autoscaling/README.md), and the reasoning — including why CPU stays on the HPA and where the 50 rps/replica target comes from — is in [`docs/architecture/custom-metrics-autoscaling.md`](../../../docs/architecture/custom-metrics-autoscaling.md).

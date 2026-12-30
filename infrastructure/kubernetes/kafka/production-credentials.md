# Production Kafka and database credentials

Kubernetes Kafka uses `SASL_SSL` and `SCRAM-SHA-512` at `pulsestream-kafka-bootstrap:9092`. The broker CA comes from `pulsestream-cluster-ca-cert`. Kubernetes mounts `ca.crt` and injects JAAS from the corresponding Strimzi-generated Secret. Docker Compose and local Maven runs default to plaintext and development database settings.

| Sealed Secret name | Keys | Consumer |
| --- | --- | --- |
| `ingestion-service-kafka-password` | `password` | `KafkaUser/ingestion-service` |
| `telemetry-processor-kafka-password` | `password` | `KafkaUser/telemetry-processor` |
| `telemetry-processor-secret` | `PULSESTREAM_POSTGRES_USERNAME`, `PULSESTREAM_POSTGRES_PASSWORD` | Processor datasource and Flyway |
| `query-service-secret` | `PULSESTREAM_POSTGRES_USERNAME`, `PULSESTREAM_POSTGRES_PASSWORD` | Query read-only datasource |

The [KafkaUser manifests](users.yaml) are the ACL source. Ingestion writes raw and DLQ. The processor reads raw and DLQ, writes raw for replay and DLQ for processing failures, and publishes processed and anomaly results. Group access is limited to `telemetry-processor` and `telemetry-processor-dlq-replay`. Query has no Kafka identity.

## Provision

1. Install the [Sealed Secrets v0.40.0 controller and matching kubeseal CLI](https://github.com/bitnami/sealed-secrets/releases/tag/v0.40.0). Wait for `deployment/sealed-secrets-controller` to be Available in `kube-system`. Back up controller keys before relying on the sealed inputs.
2. Confirm the Kubernetes context and set `ns` to the workload namespace. Fetch and verify the target controller certificate. Use independent random passwords for the Kafka identities. Use an unpadded base64url or hexadecimal encoding to keep passwords compatible with Strimzi's generated JAAS and the Kafka CLI properties format. The following Bash example reads a password file from a protected location, without a trailing newline. Disable shell tracing. Repeat with the processor's Secret name and its own input file.

   ```bash
   set -o pipefail
   umask 077
   kubeseal --controller-namespace kube-system --controller-name sealed-secrets-controller \
     --fetch-cert > "$protected_dir/controller.pem"
   kubectl create secret generic ingestion-service-kafka-password -n "$ns" \
     --from-file=password="$protected_dir/ingestion-kafka-password" --dry-run=client -o json |
     kubeseal --cert "$protected_dir/controller.pem" --scope strict -o yaml \
       > "$protected_dir/ingestion-service-kafka-password.sealed.yaml"
   kubectl apply -f "$protected_dir/ingestion-service-kafka-password.sealed.yaml"
   kubectl wait -n "$ns" --for=condition=Synced \
     sealedsecret/ingestion-service-kafka-password --timeout=120s
   ```

3. Seal database inputs the same way using both keys from the table. For an existing manually created Secret, seal the current credentials under the same name and namespace, then annotate the existing Secret `sealedsecrets.bitnami.com/managed=true` before applying its SealedSecret. Wait for `Synced`. The controller takes ownership, so deleting the SealedSecret can delete the generated Secret. Keep the processor's migration privileges and the query role's read-only grants.
4. In production, keep the cluster's Secret encryption at rest and access controls enabled. Restrict Secret and pod-creation access to authorized operators. Keep rendered SealedSecrets, plaintext inputs, and key backups in protected storage outside Git. Limit access to the staging directory and remove transient plaintext inputs after provisioning.

## Cut over an existing cluster

The service manifests require the broker listener and the Kafka Secrets that this procedure creates. Applying them earlier leaves new pods in `CreateContainerConfigError`, and existing pods keep using plaintext. Merge the promotion in step 2, but apply no service manifest before step 5.

1. Capture the running configuration before changing anything. The rollback in step 6 depends on these files. `view-last-applied` returns each manifest as it was last applied, so it can be applied again.

   ```bash
   for service in ingestion-service telemetry-processor; do
     kubectl apply view-last-applied -n "$ns" "configmap/$service-config" -o yaml \
       > "$protected_dir/$service-configmap.before.yaml"
     kubectl apply view-last-applied -n "$ns" "deployment/$service" -o yaml \
       > "$protected_dir/$service-deployment.before.yaml"
     kubectl get -n "$ns" "deployment/$service" -o yaml \
       > "$protected_dir/$service-deployment.live.yaml"
   done
   kubectl apply view-last-applied -n "$ns" kafka/pulsestream -o yaml \
     > "$protected_dir/kafka.before.yaml"
   kubectl get hpa -n "$ns" -o yaml > "$protected_dir/hpa.live.yaml"
   ```

   Compare each `.before.yaml` Deployment with its `.live.yaml` file, including the image, and resolve any drift. Confirm that no `.before.yaml` Deployment references `sasl.jaas.config`. If a resource has no last-applied configuration, take its manifest from the commit that was deployed.
2. Suspend continuous deployment reconciliation for the affected workloads. Follow steps 1 to 4 of the [release upgrade procedure](../../../docs/architecture/release-and-promotion.md#upgrading) to promote service images containing the secure-client configuration, and stop when the promotion pull request is merged. Reconcile the sealed inputs before downtime.
3. Pause ingress and manual replay. Wait for raw consumer lag and pending outbox deliveries to drain and any active replay to finish. Remove the ingestion and processor HPAs temporarily and scale both Deployments to zero. Keep the query API available if its database credentials are already reconciled.
4. Apply the Kafka manifests in the workload namespace. Wait for the Kafka resource, all four KafkaTopics, and both KafkaUsers to be Ready. Verify the single secure listener and each generated Secret. Keep the existing broker pods under Strimzi control and retain the PVCs and topic metadata.
5. Apply the secure ConfigMaps and Deployments with the promoted images. Name the files, because the service directories also contain the HPAs and an example Secret.

   ```bash
   for service in ingestion-service telemetry-processor; do
     kubectl apply -n "$ns" \
       -f "infrastructure/kubernetes/$service/configmap.yaml" \
       -f "infrastructure/kubernetes/$service/deployment.yaml"
     kubectl rollout status -n "$ns" "deployment/$service"
   done
   ```

   Wait for broker group membership. Run the security probe and the smoke checks below before reinstating the HPAs, resuming reconciliation, and reopening ingress and replay.
6. On failure, keep ingress paused and correct the failed reconciliation or client configuration. To abandon the cutover:

   1. Scale both clients to zero. Delete the new KafkaUsers while the User Operator is still running, and wait for their reconciliation to finish. This also deletes the Secrets that the new Deployments require.
   2. Reapply the captured broker configuration and wait for the Kafka resource to be Ready.
   3. Reapply the captured ConfigMaps and the complete captured Deployments. Restoring only the images keeps the reference to a deleted Secret, and no pod can start.

      ```bash
      kubectl apply -n "$ns" -f "$protected_dir/kafka.before.yaml"
      kubectl wait -n "$ns" kafka/pulsestream --for=condition=Ready --timeout=600s
      for service in ingestion-service telemetry-processor; do
        kubectl apply -n "$ns" \
          -f "$protected_dir/$service-configmap.before.yaml" \
          -f "$protected_dir/$service-deployment.before.yaml"
        kubectl rollout status -n "$ns" "deployment/$service"
      done
      ```

   4. Revert the promotion pull request before resuming reconciliation, then restore HPA settings and traffic. This restores the pre-cutover plaintext behavior and requires the same approved maintenance window.

## Rotate, revoke, and recover

- **Kafka rotation.** Schedule a brief interruption for the affected service. In a protected verification window, retain the previous JAAS under a separate temporary Secret name if testing the old password after the change. Seal a new password into the same input name. Wait for the SealedSecret to sync and the User Operator to reconcile. Test a fresh connection with the regenerated Secret before restarting the Deployment. Until that restart, a processor pod that reconnects with the old password retries every 10 seconds and reports not Ready. Verify broker operations and compare the running image IDs before and after. Run the security probe with `-RevokedKafkaUserSecret` pointing at the temporary copy, then promptly remove that copy.
- **Kafka revocation.** Stop the affected workload and suspend automation that would recreate its identity. Delete its KafkaUser while the User Operator is running, wait for finalization and deletion of the generated Secret, then remove the sealed password input. Verify a fresh connection with the revoked credential fails. ACL removal denies operations on existing authenticated sessions, which can remain connected until closed. For immediate session termination, roll the brokers through Strimzi in an approved window. Recover with a fresh principal, the same scoped ACLs, a new sealed password, and an updated Deployment Secret reference. Keep the original group IDs.
- **Database rotation.** Stage the sealed replacement for one role. Use a protected administration session to change the existing role password, such as interactive `psql \password`. Apply the staged SealedSecret, wait for sync, and restart only its consumer Deployment at the existing image digest. Verify readiness and an actual database-backed operation. If a step fails, complete the pending update or restore the previous database password and sealed input together before restarting. Revoke existing sessions separately when responding to a compromised password.
- **Recovery and CA renewal.** Back up all sealing private keys to protected storage and refresh the backup when the controller generates new keys. Restore keys before applying saved SealedSecrets on a replacement cluster. If keys are unavailable, issue new Kafka and database credentials and reseal for the replacement controller. A sealing-key change does not rotate the credentials it protects. For a Strimzi cluster CA replacement, coordinate CA trust overlap and restart clients so Kafka reloads its truststore before the old CA is retired. See the [controller backup procedure](https://github.com/bitnami/sealed-secrets#how-can-i-do-a-backup-of-my-sealedsecrets).

## Validate and collect evidence

```powershell
pwsh -File scripts/validate-kafka-security.ps1 -Namespace default
pwsh -File scripts/validate-kafka-kubernetes.ps1 -Namespace default -KafkaUserSecret kafka-diagnostics
pwsh -File scripts/validate-kafka-broker-health.ps1 -Namespace default -KafkaUserSecret kafka-diagnostics
pwsh -File scripts/validate-service-connectivity.ps1 -Namespace default -KafkaUserSecret kafka-diagnostics
pwsh -File scripts/validate-autoscaling-behavior.ps1 -Namespace default -Service telemetry-processor -KafkaUserSecret autoscaling-probe
```

Use temporary KafkaUsers for diagnostics. The User Operator can generate these short-lived passwords. For `kafka-diagnostics`, grant cluster `Describe`, topic `Create, Read, Write, Delete, DescribeConfigs` on the prefixes `pulsestream.validation.` and `pulsestream-persistence-check-`, group `Read, Delete` on `pulsestream-validation-` and `pulsestream-persistence-check-`, and literal group `Describe` for `telemetry-processor`, and literal topic `Describe, DescribeConfigs` on the four platform topics and `__consumer_offsets`. Kafka omits topics that a user cannot describe, so the broker health validator fails if any of these five is not visible. Give `autoscaling-probe` only `Write` on `telemetry.events.raw`. Delete the diagnostic users after the run. Use `-IncludePersistenceTest` only on a disposable cluster or during an approved window because it restarts a broker.

Exercise ingestion through HTTP with unique event IDs while production ingress remains paused. Verify processed output and a matching persisted row, then send a sequence that produces an anomaly and check its output and persisted row. Use authenticated query requests when the servlet principal integration is installed, or verify the rows directly using the query database role. Seed a replayable DLQ fixture using a temporary topic-scoped producer. Verify DLQ publication and use the [bounded replay procedure](../../../docs/architecture/replay-reclassification.md) to confirm republish, processing, and replay completion. After rotation, repeat the smoke check and verify the old password fails with a fresh client. Capture rollout status, image IDs, and positive and denied operation results without credential values.

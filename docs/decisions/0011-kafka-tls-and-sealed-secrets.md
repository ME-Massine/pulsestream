# ADR 0011 — Kafka TLS and production credential delivery

Status — Accepted for #275

Use the Strimzi cluster CA to authenticate brokers over TLS and SCRAM-SHA-512 to authenticate Kubernetes Kafka clients. Strimzi simple authorization applies literal ACLs to separate ingestion and processor identities. The User Operator reads each password from a Secret and publishes the JAAS configuration consumed by its workload.

Use Bitnami Sealed Secrets for the SCRAM password inputs and the existing processor and query database credentials. A cluster administrator installs the controller. Operators keep sealed payloads and key backups in protected storage outside the source repository. This fits the existing Kubernetes deployment without requiring a cloud-specific identity or an external secret backend. Strimzi keeps ownership of the cluster CA and application-facing Kafka Secrets.

Roll out during a maintenance window on the existing internal endpoint. Identity and password changes use Kubernetes reconciliation and workload restarts. Local Compose retains its developer-only plaintext broker. See the [production credentials runbook](../../infrastructure/kubernetes/kafka/production-credentials.md) for permissions, rollout, and verification.

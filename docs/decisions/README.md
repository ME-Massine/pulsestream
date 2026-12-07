# Architecture Decision Records

This directory contains the Architecture Decision Records (ADRs) for PulseStream.

## ADR Index

- [ADR 0001: Use Apache Kafka as the event streaming backbone](./0001-use-kafka.md)
- [ADR 0002: Use Spring Boot for platform services](./0002-use-spring-boot.md)
- [ADR 0003: Use PostgreSQL as the primary persistence layer for the MVP](./0003-use-postgresql-for-mvp.md)
- [ADR 0004: Use Docker Compose for local platform delivery before Kubernetes](./0004-docker-compose-before-kubernetes.md)
- [ADR 0005: Use the Strimzi operator to deploy Kafka on Kubernetes](./0005-kafka-on-kubernetes-with-strimzi.md)
- [ADR 0006: Use Java 25 LTS as the runtime baseline](./0006-java-25-runtime-baseline.md)
- [ADR 0007: Version JSON Kafka contracts with JSON Schema](./0007-json-event-contracts.md)
- [ADR 0008: Device ordering and durable bounded anomaly state](./0008-durable-anomaly-state.md)
- [ADR 0009: Recover delivery through a PostgreSQL outbox](./0009-transactional-delivery-outbox.md)
- [ADR 0010: Authoritative replay classification](0010-authoritative-replay-classification.md)
- [ADR 0011: Kafka TLS and production credential delivery](0011-kafka-tls-and-sealed-secrets.md)

## Purpose

ADRs capture important architectural decisions, their context, and their consequences.
They provide historical traceability for why the system was designed the way it was.

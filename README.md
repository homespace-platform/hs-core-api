<div align="center">

# HomeSpace Core API

**The business core of HomeSpace: users, listings, rentals, contracts and payments.**

**English** · [Tiếng Việt](README.vi.md)

![Java 21](https://img.shields.io/badge/Java%2021-2563eb?style=flat-square) ![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot%204.1-2563eb?style=flat-square) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-2563eb?style=flat-square) ![Kafka](https://img.shields.io/badge/Kafka-2563eb?style=flat-square) ![Redis](https://img.shields.io/badge/Redis-2563eb?style=flat-square) ![Last commit](https://img.shields.io/github/last-commit/homespace-platform/hs-core-api?style=flat-square&label=last%20commit) ![Commits](https://img.shields.io/github/commit-activity/t/homespace-platform/hs-core-api?style=flat-square&label=commits) [![CI](https://img.shields.io/github/actions/workflow/status/homespace-platform/hs-core-api/publish-image.yml?style=flat-square&label=build)](https://github.com/homespace-platform/hs-core-api/actions)

</div>

---

## Overview

`hs-core-api` owns the rental domain of HomeSpace. It is a Maven multi-module Spring Boot application that exposes one deployable service (`hs-api-service`, port `8081`) behind the API Gateway and registers itself in Eureka. It persists to PostgreSQL, caches in Redis and publishes domain events to Kafka through a transactional outbox.

## Key features

- **Users and eKYC** — profiles synchronised with Keycloak, identity verification through VNPT eKYC, admin KYC review.
- **Listings** — rooms, apartments and houses with policies, moderation queue, VietMap addresses and nearby places.
- **Rental workflow** — viewing appointments, rental requests, deposits and branch management.
- **E-contracts** — automatic drafts, amendments, PDF rendering (Gotenberg), SmartCA digital signatures and a lifecycle with deadline auto-resolution.
- **Payments** — monthly billing, payment proofs, VietQR, SePay memberships and ETH payments.
- **Blockchain proofs** — registers the SHA-256 of fully signed PDFs on the on-chain document registry.
- **Notifications** — outbox pattern publishes events to Kafka for the notification service.

## Role in the platform

| | |
|---|---|
| **Port / endpoint** | `8081` |
| **Depends on** | PostgreSQL, Redis, Kafka, Keycloak, S3, Gotenberg, Eureka |
| **Used by** | hs-gateway-server (routes all `/api/v1/**` business traffic) |
| **Deployment** | Docker image via GitHub Actions → Dokploy Compose |

### Architecture

```mermaid
flowchart LR
    web["Web<br/>Next.js"] & mobile["Mobile<br/>Expo"] & admin["Admin<br/>React + Vite"] --> gw["API Gateway<br/>:8080"]
    gw --> core["Core API<br/>:8081"] & ai["AI Service<br/>:8084"] & chat["Chat<br/>:8082"] & news["News<br/>:8083"] & notif["Notification<br/>:8085"]
    gw -. discovery .-> eureka["Discovery<br/>:8761"]
    kc["Keycloak"] -. JWT .-> gw
    core --> pg[("PostgreSQL")] & redis[("Redis")]
    core --> chain["Smart contracts<br/>Sepolia"]
    ai --> pgv[("pgvector")] & mongo[("MongoDB")]
    ai -. price model .- ml["Machine learning lab"]
    chat & news & notif --> mongo
    core & chat & news & kc --> kafka{{"Kafka"}} --> notif
    classDef cur fill:#2563eb,stroke:#1e3a8a,color:#fff,stroke-width:3px
    class core cur
```

## Tech stack

| Layer | Technology |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1, Spring Cloud 2025.1, Spring Security (OAuth2 resource server) |
| Data | PostgreSQL, Redis, Kafka |
| Integrations | Keycloak Admin, AWS S3, VietMap, TomTom, SePay, VNPT SmartCA / eKYC, Gotenberg, Ethereum RPC |
| Build | Maven wrapper, multi-module |

## Getting started

**Prerequisites:** JDK 21, Docker (for `hs-infra`), PostgreSQL / Redis / Kafka / Keycloak from `hs-infra`.

**Run locally**

```bash
# 1. start shared infrastructure (from hs-infra)
docker compose up -d --wait

# 2. configure
cp .env.example .env        # fill in values; never commit .env

# 3. run the service (load .env into your IDE run configuration or shell)
./mvnw -pl hs-api-service -am spring-boot:run
```

**Test and build**

```bash
./mvnw test
```

## Configuration

Configuration is provided only through environment variables (see `.env.example`). Main groups: `DATASOURCE_*`, `REDIS_*`, `KAFKA_*`, `KEYCLOAK_*`, `AWS_*`, `MAP_*`, `PAYMENT_*`, `CONTRACT_*`, `VNPT_*`, `GATEWAY_INTERNAL_SECRET`, `HOMESPACE_ENCRYPTION_KEY`. Variables are required and have no defaults, so a missing value fails fast at startup.

## Project structure

| Path | Description |
|---|---|
| `hs-api-service/` | Bootable application, REST controllers |
| `hs-user-service/` | Users, KYC, Keycloak sync |
| `hs-listing-service/` | Listings, appointments, rentals, nearby places |
| `hs-contract-service/` | Contract lifecycle, signing, blockchain registry |
| `hs-billing-service/` | Rental billing, VietQR, membership orders and receipts. The separate hs-payment-service application signs SePay forms and handles ETH provider calls. |
| `hs-storage-service/` | S3 uploads and private files |
| `hs-common-service/` | Shared code |
| `docs/` | Design notes, acceptance matrices, integration guides |

## Documentation

- [Membership payment Saga and recovery (Vietnamese)](../hs-payment-service/docs/MEMBERSHIP_PAYMENT_SAGA.md)
- [Contract lifecycle acceptance matrix](docs/CONTRACT_LIFECYCLE_ACCEPTANCE_MATRIX.md)
- [Rental workflow operations](docs/RENTAL_WORKFLOWS_OPERATIONS.md)
- [Monthly billing](docs/MONTHLY_BILLING.md)
- [SmartCA signing](docs/SMARTCA_INTEGRATION.md)
- [VNPT eKYC](docs/VNPT_EKYC.md)
- [Blockchain integration](docs/BLOCKCHAIN_INTEGRATION.md)
- [SePay membership setup](docs/SEPAY_MEMBERSHIP_SETUP.md)
- [Dokploy deployment](deploy/dokploy.md)

## Related repositories

[`hs-gateway-server`](https://github.com/homespace-platform/hs-gateway-server) · [`hs-discovery-server`](https://github.com/homespace-platform/hs-discovery-server) · [`hs-infra`](https://github.com/homespace-platform/hs-infra) · [`hs-smart-contract-blockchain`](https://github.com/homespace-platform/hs-smart-contract-blockchain) · [`hs-notification-service`](https://github.com/homespace-platform/hs-notification-service)

---

<div align="center">

Part of **[HomeSpace Platform](https://github.com/homespace-platform)**

</div>

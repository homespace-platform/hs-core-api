<div align="center">

# HomeSpace Core API

**Lõi nghiệp vụ của HomeSpace: người dùng, tin đăng, thuê nhà, hợp đồng và thanh toán.**

**Tiếng Việt** · [English](README.md)

![Java 21](https://img.shields.io/badge/Java%2021-2563eb?style=flat-square) ![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot%204.1-2563eb?style=flat-square) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-2563eb?style=flat-square) ![Kafka](https://img.shields.io/badge/Kafka-2563eb?style=flat-square) ![Redis](https://img.shields.io/badge/Redis-2563eb?style=flat-square) ![Last commit](https://img.shields.io/github/last-commit/homespace-platform/hs-core-api?style=flat-square&label=last%20commit) ![Commits](https://img.shields.io/github/commit-activity/t/homespace-platform/hs-core-api?style=flat-square&label=commits) [![CI](https://img.shields.io/github/actions/workflow/status/homespace-platform/hs-core-api/publish-image.yml?style=flat-square&label=build)](https://github.com/homespace-platform/hs-core-api/actions)

</div>

---

## Tổng quan

`hs-core-api` sở hữu toàn bộ nghiệp vụ thuê nhà của HomeSpace. Đây là ứng dụng Spring Boot nhiều module Maven, chỉ triển khai một service (`hs-api-service`, cổng `8081`) phía sau API Gateway và đăng ký vào Eureka. Dữ liệu lưu PostgreSQL, cache Redis, sự kiện nghiệp vụ gửi Kafka qua transactional outbox.

## Tính năng chính

- **Người dùng và eKYC** — hồ sơ đồng bộ với Keycloak, xác thực danh tính qua VNPT eKYC, admin duyệt KYC.
- **Tin đăng** — phòng, căn hộ, nhà nguyên căn kèm chính sách, hàng chờ kiểm duyệt, địa chỉ VietMap và tiện ích xung quanh.
- **Quy trình thuê** — lịch xem nhà, yêu cầu thuê, đặt cọc và quản lý chi nhánh.
- **Hợp đồng điện tử** — tự tạo bản nháp, phụ lục, xuất PDF (Gotenberg), ký số SmartCA và vòng đời có tự xử lý khi quá hạn.
- **Thanh toán** — hóa đơn hằng tháng, minh chứng thanh toán, VietQR, gói hội viên SePay và thanh toán ETH.
- **Bằng chứng blockchain** — ghi SHA-256 của PDF đã ký đủ lên registry on-chain.
- **Thông báo** — outbox đẩy sự kiện sang Kafka cho notification service.

## Vai trò trong hệ thống

| | |
|---|---|
| **Cổng / điểm truy cập** | `8081` |
| **Phụ thuộc** | PostgreSQL, Redis, Kafka, Keycloak, S3, Gotenberg, Eureka |
| **Được dùng bởi** | hs-gateway-server (routes all `/api/v1/**` business traffic) |
| **Triển khai** | Docker image via GitHub Actions → Dokploy Compose |

### Kiến trúc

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

## Công nghệ

| Hạng mục | Công nghệ |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1, Spring Cloud 2025.1, Spring Security (OAuth2 resource server) |
| Data | PostgreSQL, Redis, Kafka |
| Integrations | Keycloak Admin, AWS S3, VietMap, TomTom, SePay, VNPT SmartCA / eKYC, Gotenberg, Ethereum RPC |
| Build | Maven wrapper, multi-module |

## Bắt đầu

**Yêu cầu:** JDK 21, Docker (cho `hs-infra`), PostgreSQL / Redis / Kafka / Keycloak từ `hs-infra`.

**Chạy local**

```bash
# 1. start shared infrastructure (from hs-infra)
docker compose up -d --wait

# 2. configure
cp .env.example .env        # fill in values; never commit .env

# 3. run the service (load .env into your IDE run configuration or shell)
./mvnw -pl hs-api-service -am spring-boot:run
```

**Kiểm thử và build**

```bash
./mvnw test
```

## Cấu hình

Cấu hình chỉ qua biến môi trường (xem `.env.example`). Nhóm chính: `DATASOURCE_*`, `REDIS_*`, `KAFKA_*`, `KEYCLOAK_*`, `AWS_*`, `MAP_*`, `PAYMENT_*`, `CONTRACT_*`, `VNPT_*`, `GATEWAY_INTERNAL_SECRET`, `HOMESPACE_ENCRYPTION_KEY`. Biến là bắt buộc và không có giá trị mặc định nên thiếu biến sẽ báo lỗi ngay khi khởi động.

## Cấu trúc thư mục

| Đường dẫn | Mô tả |
|---|---|
| `hs-api-service/` | Ứng dụng khởi chạy, REST controller |
| `hs-user-service/` | Người dùng, KYC, đồng bộ Keycloak |
| `hs-listing-service/` | Tin đăng, lịch hẹn, yêu cầu thuê, tiện ích xung quanh |
| `hs-contract-service/` | Vòng đời hợp đồng, ký số, registry blockchain |
| `hs-billing-service/` | Hóa đơn thuê, VietQR, đơn và phiếu thu hội viên. Ứng dụng hs-payment-service riêng ký form SePay và xử lý kết nối ETH. |
| `hs-storage-service/` | Upload S3 và tệp riêng tư |
| `hs-common-service/` | Mã dùng chung |
| `docs/` | Ghi chú thiết kế, ma trận nghiệm thu, hướng dẫn tích hợp |

## Tài liệu

- [Saga thanh toán hội viên và hướng dẫn demo](../hs-payment-service/docs/MEMBERSHIP_PAYMENT_SAGA.md)
- [Ma trận nghiệm thu vòng đời hợp đồng](docs/CONTRACT_LIFECYCLE_ACCEPTANCE_MATRIX.md)
- [Vận hành quy trình thuê](docs/RENTAL_WORKFLOWS_OPERATIONS.md)
- [Hóa đơn hằng tháng](docs/MONTHLY_BILLING.md)
- [Ký số SmartCA](docs/SMARTCA_INTEGRATION.md)
- [VNPT eKYC](docs/VNPT_EKYC.md)
- [Tích hợp blockchain](docs/BLOCKCHAIN_INTEGRATION.md)
- [Cài đặt gói hội viên SePay](docs/SEPAY_MEMBERSHIP_SETUP.md)
- [Triển khai Dokploy](deploy/dokploy.md)

## Repo liên quan

[`hs-gateway-server`](https://github.com/homespace-platform/hs-gateway-server) · [`hs-discovery-server`](https://github.com/homespace-platform/hs-discovery-server) · [`hs-infra`](https://github.com/homespace-platform/hs-infra) · [`hs-smart-contract-blockchain`](https://github.com/homespace-platform/hs-smart-contract-blockchain) · [`hs-notification-service`](https://github.com/homespace-platform/hs-notification-service)

---

<div align="center">

Thuộc **[Nền tảng HomeSpace](https://github.com/homespace-platform)**

</div>

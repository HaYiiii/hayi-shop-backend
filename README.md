# hayi-shop-backend

Backend HaYi Shop — Spring Boot modular monolith (Spring Modulith), MySQL 8.0, Flyway.

Tài liệu chuẩn (nguồn sự thật nghiệp vụ & thiết kế): `../../HaYi-Shop-Canonical-VI/`
— đặc biệt `docs/architecture/SOURCE-STRUCTURE.md`, `IMPLEMENTATION-PLAN.md`, `erd/`, `api/`.

## Yêu cầu

- JDK 25 (`brew install openjdk@25`, rồi `export JAVA_HOME=/opt/homebrew/opt/openjdk@25`)
- Docker (MySQL 8.0 + SeaweedFS cho local, Testcontainers cho test)

## Lệnh thường dùng

```bash
./gradlew build                 # compile + toàn bộ test (cần Docker)
./gradlew bootRun               # chạy app; tự khởi động compose.yaml (MySQL, SeaweedFS)
./gradlew test --tests '*ModularityTest'   # kiểm tra ranh giới module
```

Chạy với Testcontainers thay vì compose: chạy `TestHayiShopApplication` (src/test). Cấu hình test tắt Outbox relay và
các job định kỳ, nên khi chạy app theo cách này cần thêm `--hayi.outbox.relay.enabled=true --hayi.jobs.enabled=true`
để sự kiện được gửi đi (SSE, chuyển giỏ hàng…) và các job chạy. Job chạy dưới ShedLock (bảng `shedlock`), nên nhiều
instance không chạy trùng một job.

Dọn storage (BE #166, File Storage §18.8), cấu hình bằng duration của Spring:

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.storage.cleanup.orphan-threshold` | `1h` | Upload chưa finalize bị dọn khi quá `upload_expires_at` + ngưỡng này; object `FAILED` khi lỗi đã quá ngưỡng này |
| `hayi.storage.cleanup.deletion-grace` | `7d` | Object `ARCHIVED` (business đã gỡ liên kết) bị xoá khỏi bucket sau thời gian này, tính từ `archived_at` |
| `hayi.storage.cleanup.unlinked-age` | `7d` | Chứng từ thanh toán `ACTIVE` không giao dịch nào tham chiếu (chưa gắn hoặc đã bị thay) bị xoá sau thời gian này kể từ finalize (bucket private) |
| `hayi.jobs.orphan-file-cleanup.interval`, `hayi.jobs.storage-deletion-cleanup.interval` | `1h` | Chu kỳ hai job |

Ngoài chứng từ thanh toán không được gắn (dòng trên), object `ACTIVE` và `QUARANTINED` không bao giờ bị job xoá; chứng từ đang gắn vào một giao dịch cũng vậy.

Hết hàng có hạn (BE #217, API 08 §3): job `sold-out-reopen` mở lại món, size, option có `sold_out_until` đã tới.

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.jobs.sold-out-reopen.interval` | `1m` | Chu kỳ job; món mở lại trễ nhất khoảng một chu kỳ sau `until` |
| `hayi.jobs.sold-out-reopen.initial-delay` | `1m` | Chờ sau khi app khởi động |

Giờ yên lặng (BE #228, Notification §14.6): thông báo không khẩn tạo trong giờ yên lặng của người nhận chờ tới hết giờ;
job `notification-quiet-hours-release` đưa chúng vào Notification Center và báo lên stream SSE.

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.jobs.notification-quiet-hours-release.interval` | `1m` | Chu kỳ job; thông báo hiện trễ nhất khoảng một chu kỳ sau giờ kết thúc |
| `hayi.jobs.notification-quiet-hours-release.initial-delay` | `1m` | Chờ sau khi app khởi động |

Nhắc thanh toán (BE #229, Decision BM2, BM3): job `notification-payment-reminders` báo khách `PAYMENT_EXPIRING` khi mã QR
còn 5 phút tới `expiresAt`, và báo Staff có `PAYMENT_VERIFY` tại chi nhánh `PAYMENT_REVIEW_REMINDER` khi chuyển khoản
khách báo đã chờ 10 phút chưa ai xử lý (bỏ qua chuyển khoản báo quá 24 giờ). Mỗi giao dịch chỉ nhắc một lần.

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.jobs.notification-payment-reminders.interval` | `1m` | Chu kỳ job; lời nhắc trễ nhất khoảng một chu kỳ |
| `hayi.jobs.notification-payment-reminders.initial-delay` | `1m` | Chờ sau khi app khởi động |

Tóm tắt hết hàng (BE #230, Notification §14.10, Decision BQ4): job `notification-sold-out-digest` chạy mỗi phút, gửi
bản tóm tắt lúc **09:00** và **21:00** giờ chi nhánh cho Staff có `SOLD_OUT_MANAGE` tại chi nhánh còn món hết / tạm
ngưng; mỗi chi nhánh + ngày + khung một lần (`ntf_sold_out_digest`). Khung trễ quá 1 giờ (app vừa khởi động lại) thì bỏ,
không gửi bù. Mục bị gỡ khỏi menu không tính là hết hàng, cũng không tính là đã mở lại (Decision BQ5). Lỗi ở một chi nhánh
chỉ bỏ qua chi nhánh đó (ghi log), các chi nhánh khác vẫn nhận; lần chạy sau thử lại khi khung còn trong 1 giờ.

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.jobs.notification-sold-out-digest.interval` | `1m` | Chu kỳ kiểm tra; bản tóm tắt đi trễ nhất khoảng một chu kỳ sau 09:00 / 21:00 |
| `hayi.jobs.notification-sold-out-digest.initial-delay` | `1m` | Chờ sau khi app khởi động |

Giới hạn upload của Customer (BE #173), vượt → `429 RATE_LIMITED` + `Retry-After`:

| Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|
| `hayi.storage.customer-upload.per-hour` | `20` | Số upload intent mỗi Customer trong một giờ (cửa sổ tính từ intent đầu; đếm trong bộ nhớ từng instance như rate limit public) |
| `hayi.storage.customer-upload.max-open` | `5` | Số intent đang mở (`PENDING_UPLOAD` chưa hết hạn) cùng lúc, đếm trong DB |

## Owner đầu tiên, khóa ký JWT & MFA

- **Owner bootstrap** (Decision K1): trên môi trường mới, khởi động app một lần với
  `HAYI_BOOTSTRAP_OWNER_EMAIL` + `HAYI_BOOTSTRAP_OWNER_PASSWORD` (mật khẩu tạm, ≥ 12 ký tự). App tạo OWNER,
  bắt đổi mật khẩu ở lần đăng nhập đầu; đã có OWNER thì bỏ qua. Xóa hai biến sau khi xong.
  Nếu chưa có OWNER mà email đã thuộc một user khác, app **dừng khởi động** (`IllegalStateException`
  "Owner bootstrap email already belongs to a user"), không gắn OWNER cho user có sẵn: dùng email khác.
- **Khóa ký JWT**: `HAYI_SECURITY_SIGNING_KEY` = JWK riêng tư P-256 (JSON, có `kid`). `./gradlew bootRun` và test dùng
  khóa tạm sinh lúc khởi động (`hayi.security.allow-ephemeral-key=true`), nên phiên mất khi restart.
- **MFA** (Decision D4, L): role STORE (Owner/Admin) phải enroll TOTP ở lần đăng nhập đầu, sau đó nhập mã TOTP mỗi lần
  login. Secret TOTP mã hóa AES-256-GCM bằng `HAYI_SECURITY_MFA_ENCRYPTION_KEY` (32 byte ngẫu nhiên, base64, ví dụ
  `openssl rand -base64 32`); thiếu khóa thì app không khởi động. `./gradlew bootRun` dùng khóa dev cố định trong
  `build.gradle.kts` để secret đã enroll vẫn dùng được sau restart — không dùng khóa đó ở môi trường nào khác.
  `hayi.security.require-mfa` mặc định `true` (fail-closed); chỉ khi chạy local mới được tắt
  (`./gradlew bootRun --args='--hayi.security.require-mfa=false'`), app sẽ log WARN.

```bash
HAYI_BOOTSTRAP_OWNER_EMAIL=owner@hayi.local HAYI_BOOTSTRAP_OWNER_PASSWORD='mat khau tam thoi 01' ./gradlew bootRun
```

## Container image

`Dockerfile` hai stage (BE #194): build bằng Gradle trên JDK 25 (không chạy test, CI đã chạy), chạy trên JRE 25 với
Spring Boot layered jar, user `hayi` không phải root, `TZ=UTC`, cổng `8080`. Image không chứa secret nào.

- CI (`.github/workflows/ci.yml`, job **Container image**): PR chỉ build image; push lên `main` sau khi **Build & test**
  xanh thì đẩy `ghcr.io/hayiiii/hayi-shop-backend:<sha>` và `:main` (dùng `GITHUB_TOKEN`, quyền `packages: write`).
- Cấu hình qua biến môi trường: `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD`, `HAYI_SECURITY_SIGNING_KEY`,
  `HAYI_SECURITY_MFA_ENCRYPTION_KEY`, `HAYI_STORAGE_*` (xem `application.yaml`). Health:
  `/actuator/health/liveness` và `/actuator/health/readiness`.

Staging chạy image này với profile `staging`, mọi giá trị từ biến môi trường: xem [docs/staging.md](docs/staging.md)
(BE #195). Chưa có OTP sender thật: adapter dev (ghi mã ra log) chỉ có ở `local`, `test`, `staging`; profile khác
không khởi động được cho tới khi có nhà cung cấp SMS.

Chạy thử local trên MySQL của `compose.yaml` (khóa tạm và profile `local` chỉ cho máy dev, như `bootRun`):

```bash
docker build -t hayi-shop-backend:local .
```

```bash
docker compose up -d mysql seaweedfs
```

```bash
docker run --rm -p 8080:8080 --network "$(basename "$PWD")_default" \
  -e SPRING_PROFILES_ACTIVE=local \
  -e SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/hayi_shop \
  -e SPRING_DATASOURCE_USERNAME=hayi -e SPRING_DATASOURCE_PASSWORD=hayi_dev \
  -e HAYI_SECURITY_ALLOW_EPHEMERAL_KEY=true \
  -e HAYI_SECURITY_MFA_ENCRYPTION_KEY="$(openssl rand -base64 32)" \
  -e HAYI_STORAGE_ENDPOINT=http://seaweedfs:8333 \
  hayi-shop-backend:local
```

```bash
curl -s localhost:8080/actuator/health/readiness
```

## Chạy cả hệ thống (deploy)

`deploy/compose.yaml` chạy đủ 5 service trên một Docker host: `mysql`, `seaweedfs`, `backend`, `customer-web`,
`backoffice-web`. Image lấy từ GHCR (`:main` hoặc `:<sha>`, CI của từng repo đẩy lên). Dockerfile của hai web nằm
ở repo `hayi-shop-frontend` (`apps/*/Dockerfile`).

Máy chủ staging có HTTPS (Caddy, `deploy/compose.server.yaml`, image theo SHA, backup hằng đêm): cài, nâng cấp,
rollback, khôi phục trong [deploy/RUNBOOK.md](deploy/RUNBOOK.md); tạo máy trên AWS: [deploy/AWS.md](deploy/AWS.md).

```bash
cp deploy/env.example deploy/.env      # điền secret; deploy/.env không bao giờ commit
```

```bash
docker compose -f deploy/compose.yaml --env-file deploy/.env up -d --wait
```

| Service | Cổng host (mặc định) | Ghi chú |
|---|---|---|
| customer-web | 3000 | proxy `/api/customer`, `/api/public` tới backend |
| backoffice-web | 8081 | nginx, proxy `/api/*` tới backend |
| seaweedfs | 8333 | trình duyệt PUT ảnh thẳng vào URL pre-signed |
| backend, mysql | không mở | chỉ trong mạng compose |

- Build từ mã nguồn thay vì kéo GHCR (vd. máy ARM: image GHCR hiện chỉ có `linux/amd64`): thêm
  `-f deploy/compose.build.yaml --build`; repo frontend nằm cạnh repo này hoặc đặt `HAYI_FRONTEND_DIR`.
- `HAYI_STORAGE_ENDPOINT` phải tới được từ cả backend lẫn trình duyệt (chữ ký pre-signed gắn với host). Mặc định
  `http://storage.localhost:8333`: trình duyệt hiểu `*.localhost` là máy này, còn backend đi qua `extra_hosts`. Trên
  server, đặt URL công khai của storage (hoặc S3 thật + CDN qua `HAYI_STORAGE_PUBLIC_BASE_URL`).
- Server chạy SeaweedFS cần `s3.json` riêng (`HAYI_SEAWEEDFS_S3_CONFIG`); `docker/seaweedfs/s3.json` chỉ dành cho dev.
- `HAYI_RATE_LIMIT_TRUSTED_PROXIES` mặc định là subnet của mạng compose (`HAYI_DOCKER_SUBNET`), vì hai web là hop
  proxy duy nhất tới backend (AU3). Có CDN/ingress phía trước thì thêm dải IP của nó.
- `compose.yaml` một mình chạy profile `local`; `compose.server.yaml` chạy `staging` ([docs/staging.md](docs/staging.md)). Cả hai ghi OTP ra log: môi trường thật cần OTP sender thật trước đã.

## Cấu trúc

```text
src/main/java/vn/hayi/shop/
├── shared/      shared kernel (OPEN module)
├── platform/    hạ tầng kỹ thuật (OPEN module)
└── <context>/   17 bounded context: api / web / application / domain / infrastructure
api-spec/        OpenAPI 3.1 design-first (public, customer, backoffice)
src/main/resources/db/migration/   Flyway, tạo theo slice (DDL từ ERD)
```

Quy tắc: module khác chỉ được dùng package `<context>.api`. `ModularityTest` fail nếu vi phạm.

## Local storage

MinIO không còn phát hành image → dùng **SeaweedFS** (S3-compatible). Credential trong
`docker/seaweedfs/s3.json` chỉ dành cho dev.

Hai bucket (Storage §18.7, Decision BG1):

| Bucket | Biến môi trường (mặc định) | Dùng cho | Đọc ẩn danh |
|---|---|---|---|
| public | `HAYI_STORAGE_PUBLIC_BUCKET` (`hayi-public`) | ảnh sản phẩm, danh mục | có |
| private | `HAYI_STORAGE_PRIVATE_BUCKET` (`hayi-private`) | chứng từ thanh toán (`PAYMENT_EVIDENCE`) | **không bao giờ** |

Local/test tự tạo bucket (`hayi.storage.create-bucket`). Môi trường khác: tạo sẵn bucket private, không cấp quyền
đọc ẩn danh, rồi đặt `HAYI_STORAGE_PRIVATE_BUCKET`.

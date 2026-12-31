# Staging: cấu hình backend (BE #195)

Image `ghcr.io/hayiiii/hayi-shop-backend:<sha>` chạy với `SPRING_PROFILES_ACTIVE=staging`. Profile này
(`src/main/resources/application-staging.yaml`) đọc **mọi** giá trị từ biến môi trường. Biến bắt buộc mà thiếu, hoặc có
đặt nhưng để trống, thì app dừng ngay lúc khởi động và log tên biến (`hayi.required-settings`); không có giá trị mặc
định ngầm. Deploy (Compose, Caddy, bucket, backup) là BE #196.

Không bao giờ commit giá trị thật. Ví dụ dưới đây chỉ để hiểu định dạng.

## Biến môi trường

| Biến | Bắt buộc | Ý nghĩa | Ví dụ |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | có | Luôn là `staging` | `staging` |
| `HAYI_DB_URL` | có | JDBC URL của MySQL 8.0 | `jdbc:mysql://mysql:3306/hayi_shop` |
| `HAYI_DB_USERNAME` | có | User MySQL của app (quyền DDL cho Flyway) | `hayi` |
| `HAYI_DB_PASSWORD` | có | Mật khẩu MySQL | *(secret)* |
| `HAYI_SECURITY_ISSUER` | có | `iss` của JWT | `https://api.staging.hayi.vn` |
| `HAYI_SECURITY_SIGNING_KEY` | có | Khóa ES256 private dạng JWK JSON, có `kid`, chỉ dùng cho staging | *(secret)* `{"kty":"EC","crv":"P-256","kid":"stg-1",...}` |
| `HAYI_SECURITY_MFA_ENCRYPTION_KEY` | có | AES-256 (đúng 32 byte, base64) mã hóa secret TOTP (Decision L3); đổi khóa làm mất TOTP đã enroll | *(secret)* `openssl rand -base64 32` |
| `HAYI_RATE_LIMIT_TRUSTED_PROXIES` | có | IP/CIDR các hop đứng trước API, cách nhau dấu phẩy: reverse proxy và web server proxy `/api/*` (Decision W9, AU3) | `172.18.0.0/16` |
| `HAYI_STORAGE_ENDPOINT` | có | Endpoint S3-compatible, URL **public** (HTTPS). Backend gọi API S3 qua nó, và URL upload ký sẵn (presigned `PUT`) mà trình duyệt dùng cũng trỏ vào nó, nên **cả backend lẫn trình duyệt** phải tới được. Không dùng tên nội bộ của Docker (`http://seaweedfs:8333`): trình duyệt không phân giải được và upload sẽ hỏng | `https://s3.staging.hayi.vn` |
| `HAYI_STORAGE_REGION` | không | Region S3 (mặc định `us-east-1`) | `us-east-1` |
| `HAYI_STORAGE_ACCESS_KEY` | có | Access key S3 | *(secret)* |
| `HAYI_STORAGE_SECRET_KEY` | có | Secret key S3 | *(secret)* |
| `HAYI_STORAGE_PUBLIC_BUCKET` | có | Bucket ảnh public (đọc ẩn danh) | `hayi-public` |
| `HAYI_STORAGE_PRIVATE_BUCKET` | có | Bucket chứng từ private, không bao giờ đọc ẩn danh (Decision BG1) | `hayi-private` |
| `HAYI_STORAGE_PUBLIC_BASE_URL` | có | URL trình duyệt dùng để tải ảnh public | `https://img.staging.hayi.vn` |
| `HAYI_BOOTSTRAP_OWNER_EMAIL` | lần đầu | Tạo Owner đầu tiên trên DB mới (Decision K1); bỏ đi sau khi đã tạo | `owner@example.com` |
| `HAYI_BOOTSTRAP_OWNER_PASSWORD` | lần đầu | Mật khẩu tạm của Owner đó, đổi ở lần đăng nhập đầu | *(secret)* |
| `HAYI_STAGING_SEED` | không | `true`: seed dữ liệu UAT lúc khởi động (BE #198, idempotent; chỉ chạy trên profile `staging` và `local`, profile khác thì backend không khởi động) | `false` |
| `HAYI_SEED_QR_BANK_CODE` / `_ACCOUNT_NO` / `_ACCOUNT_NAME` | không | Người nhận VietQR của Branch seed (mã ngân hàng theo danh sách VietQR, Decision BF5); thiếu thì QR tắt | `VCB` |
| `HAYI_SEED_STAFF_EMAIL_DOMAIN` | không | Tên miền email đăng nhập của 3 nhân viên seed (mặc định `uat.hayi.vn`) | `uat.hayi.vn` |
| `HAYI_RATE_LIMIT_PUBLIC_GET` / `_RESOLVE` | không | Giới hạn mỗi IP mỗi phút trên `/api/public/v1` (mặc định 120 / 30) | `120` |
| `HAYI_PAYMENT_REVIEW_EXPIRING_WINDOW` | không | Label `PAYMENT_EXPIRING` trước hạn bao lâu (mặc định `5m`) | `5m` |

## Hành vi của profile `staging`

- **Flyway** chạy migration lúc khởi động. **Jobs** (hết hạn Payment, auto-cancel review) và **Outbox relay** bật;
  ShedLock (bảng `shedlock`) giữ mỗi job chạy ở một instance.
- **OTP:** dùng adapter dev, mã OTP ghi ra log (`DEV OTP (not sent) …`, mức WARN). Đây là quyết định của người dùng
  (2026-12-20) cho staging; tester đọc mã trong log. Production không có adapter này nên không khởi động được cho tới khi
  có nhà cung cấp SMS thật (test `LogOtpSenderProfileTest`).
- **Cookie / CSRF / CORS:** mỗi web chuyển tiếp `/api/*` cùng origin sang API (Decision AU1). Cookie là host-only theo
  origin của web nên không cần cấu hình domain. CORS tắt (AU2). Không có biến nào cho phần này.
- **Actuator:** chỉ mở `health`, cho smoke check của deploy:
  - `/actuator/health/liveness`
  - `/actuator/health/readiness` (gồm DB)

  Cả hai chỉ trả `{"status":"UP"}`, không có chi tiết hay tên thành phần. `info`, `prometheus`, `modulith` đóng.
- **MFA** bắt buộc cho role STORE (`require-mfa: true`). Khóa ký tạm (ephemeral) bị tắt.
- Log JSON (logstash) ra stdout, giờ UTC.

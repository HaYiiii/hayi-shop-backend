# Runbook: HaYi Shop trên một máy chủ (staging)

Cả 5 service (MySQL, SeaweedFS, backend, customer-web, backoffice-web) chạy trên **một máy x86_64 có Docker**, có
**Caddy** đứng trước cấp HTTPS (Let's Encrypt). Ticket BE #196. Riêng phần tạo máy trên AWS: [AWS.md](AWS.md).

```text
Internet ──443──▶ Caddy ──▶ shop.<host>    → customer-web ──/api──▶ backend ──▶ MySQL
                         ──▶ admin.<host>   → backoffice-web ─/api─▶ backend
                         ──▶ storage.<host> → SeaweedFS (trình duyệt PUT/GET ảnh qua URL pre-signed)
```

| File | Dùng để |
|---|---|
| `compose.yaml` + `compose.server.yaml` | stack trên máy chủ: chỉ Caddy mở cổng 80/443, image theo SHA, base image ghim digest |
| `dc.sh` | `docker compose` với đúng hai file trên và `deploy/.env`: `deploy/dc.sh ps`, `deploy/dc.sh logs -f backend` |
| `init-env.sh` | sinh `deploy/.env` + `deploy/s3.json` (mọi secret) một lần cho môi trường mới |
| `storage-init.sh` | chạy mỗi lần `up`: tạo bucket, **chứng minh bucket private từ chối GET ẩn danh** (403) và bucket public đọc được; sai thì backend không khởi động |
| `backup.sh` / `restore.sh` | dump MySQL mỗi đêm, giữ 7 ngày / khôi phục một bản dump |
| `Caddyfile` | ba host; `flush_interval -1` để SSE không bị Caddy giữ lại |

**Bạn phải tự chuẩn bị** (cũng ghi ở đầu `env.example`): máy chủ x86_64 mở cổng 22/80/443; host công khai (sslip.io
miễn phí: IP `13.250.1.2` → `13-250-1-2.sslip.io`); email Owner; token GitHub `read:packages` **chỉ khi** package
GHCR để private (hiện đang public).

**Giới hạn hiện tại:** backend chạy profile `staging` ([docs/staging.md](../docs/staging.md)): mã OTP của **khách hàng** được ghi vào log thay vì
gửi SMS. Hợp cho staging, chưa mở cho khách thật. Xem mã: `deploy/dc.sh logs backend | grep "DEV OTP"`.

---

## 1. Cài lần đầu trên máy mới

SSH vào máy (Ubuntu 24.04), rồi:

**Swap** (dự phòng lúc build/pull hoặc khi RAM chạm trần; máy 4 GB vẫn nên có):

```bash
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile && echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

**Tường lửa:** trên cloud, dùng security group / firewall của nhà cung cấp (chỉ 22 từ IP của bạn, 80 và 443 từ mọi
nơi). VPS không có firewall bên ngoài thì bật `ufw`:

```bash
sudo ufw allow 22/tcp && sudo ufw allow 80/tcp && sudo ufw allow 443/tcp && sudo ufw --force enable
```

> Docker tự mở cổng nó publish, đi vòng qua `ufw`; vì vậy `compose.server.yaml` chỉ publish 80/443 của Caddy.

**Docker Engine + plugin Compose** (script chính thức cài `docker-ce` và `docker-compose-plugin`; cần Compose 2.24+ cho `!reset`):

```bash
curl -fsSL https://get.docker.com | sudo sh && sudo usermod -aG docker "$USER"
```

Thoát SSH rồi vào lại để nhóm `docker` có hiệu lực. Kiểm tra: `docker compose version`.

**Chỉ khi package GHCR là private:** `docker login ghcr.io -u <github user>`, dán token `read:packages` làm mật khẩu.

**Mã nguồn** (chỉ cần thư mục `deploy/`, nhưng clone cả repo cho dễ cập nhật):

```bash
git clone https://github.com/HaYiiii/hayi-shop-backend.git ~/hayi-shop-backend && cd ~/hayi-shop-backend
```

**Secret** (thay host và email):

```bash
deploy/init-env.sh 13-250-1-2.sslip.io <email-owner>
```

Script ghi `deploy/.env` và `deploy/s3.json`, lấy SHA `main` hiện tại của backend và frontend làm tag image, rồi in
**mật khẩu tạm của Owner**: chép lại. Không bao giờ ghi đè file đã có. **Lưu `deploy/.env` vào trình quản lý mật
khẩu:** mất `HAYI_SECURITY_MFA_ENCRYPTION_KEY` là mọi TOTP đã đăng ký vô dụng; mất mật khẩu MySQL là mất dữ liệu.

**Chạy:**

```bash
deploy/dc.sh up -d --wait
```

Lần đầu mất vài phút (kéo image, migration, Caddy lấy chứng chỉ). `deploy/dc.sh ps`: mọi service `running`/`healthy`,
riêng `storage-init` là `Exited (0)`. Log của nó phải có `anonymous GET 403 as expected` cho bucket private:

```bash
deploy/dc.sh logs storage-init
```

**Owner đăng nhập lần đầu:** mở `https://admin.<host>`, đăng nhập bằng email + mật khẩu tạm. App bắt đổi mật khẩu
(Decision K3), rồi đăng ký TOTP (quét QR, lưu mã khôi phục). Xong thì xóa hai dòng `HAYI_BOOTSTRAP_OWNER_*` trong
`deploy/.env` và chạy lại `deploy/dc.sh up -d --wait`.

**Backup mỗi đêm** (`crontab -e`, thêm một dòng; sửa đường dẫn nếu user không phải `ubuntu`):

```text
0 3 * * * /home/ubuntu/hayi-shop-backend/deploy/backup.sh >> /home/ubuntu/backup/backup.log 2>&1
```

Chạy thử ngay một lần: `deploy/backup.sh`, rồi `ls -l ~/backup`. Bản dump nằm trên cùng máy: thỉnh thoảng chép về
máy bạn (`scp 'ubuntu@<ip>:backup/*.sql.gz' ./`), vì hỏng ổ là mất cả hai.

## 2. Chọn phiên bản

Image được đẩy lên GHCR với tag là **SHA đầy đủ của commit** khi CI của `main` xanh (`:main` cũng có, nhưng không
dùng để deploy: không biết đang chạy bản nào, không rollback được). Tag nằm trong `deploy/.env`:

```text
HAYI_BACKEND_TAG=<sha 40 ký tự của hayi-shop-backend>
HAYI_FRONTEND_TAG=<sha 40 ký tự của hayi-shop-frontend>
```

SHA mới nhất: `git ls-remote https://github.com/HaYiiii/hayi-shop-backend.git refs/heads/main` (frontend tương tự).
Chỉ chọn commit mà CI đã xanh, không thì image chưa tồn tại.

## 3. Nâng cấp

1. **Backup trước:** `deploy/backup.sh`. Ghi lại hai tag đang chạy: `grep _TAG deploy/.env`.
2. Cập nhật file deploy: `git pull`.
3. Sửa `HAYI_BACKEND_TAG` / `HAYI_FRONTEND_TAG` trong `deploy/.env` sang SHA mới (`nano deploy/.env`).
4. `deploy/dc.sh pull && deploy/dc.sh up -d --wait`. Flyway chạy migration mới khi backend khởi động.
5. Kiểm tra: `deploy/dc.sh ps`, mở shop và admin.

## 4. Rollback về bản trước

**Không có migration mới giữa hai bản** (thường gặp): đặt lại hai tag cũ trong `deploy/.env`, rồi
`deploy/dc.sh up -d --wait`. Xong.

**Bản mới đã chạy migration** (`git diff <sha cũ> <sha mới> --stat -- src/main/resources/db/migration`): Flyway không
lùi schema. Backend cũ vẫn khởi động (Flyway bỏ qua migration "tương lai"), nhưng có thể hỏng khi gặp bảng/cột mới.
An toàn nhất: đặt lại tag cũ, rồi **khôi phục bản backup lấy ở bước 3.1** (mục 5). Mọi dữ liệu ghi sau lúc backup
sẽ mất, nên ưu tiên sửa tiến (deploy bản vá) nếu được.

Nếu file deploy cũng đổi: `git log --oneline -- deploy/`, rồi `git checkout <commit> -- deploy/` trước khi `up`.

## 5. Khôi phục một bản backup

```bash
ls -l ~/backup
```

```bash
deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz
```

Script hỏi xác nhận (gõ `RESTORE`), dừng backend và hai web, xóa database hiện tại, nạp bản dump, rồi `up` lại.
Ảnh trong SeaweedFS không nằm trong bản dump MySQL: volume `seaweedfs-data` vẫn giữ nguyên.

Sang máy mới: cài theo mục 1 nhưng **chép `deploy/.env` và `deploy/s3.json` cũ** thay vì chạy `init-env.sh`, chạy
`up`, rồi `restore.sh`.

## 6. Vận hành hằng ngày

| Việc | Lệnh |
|---|---|
| Trạng thái | `deploy/dc.sh ps` |
| Log | `deploy/dc.sh logs -f backend` (Ctrl+C để thoát) |
| Khởi động lại một service | `deploy/dc.sh restart backend` |
| Dừng cả stack (giữ dữ liệu) | `deploy/dc.sh down` (**không** thêm `-v`: `-v` xóa luôn database và ảnh) |
| RAM | `free -h`, `docker stats --no-stream` |

## Gặp lỗi

| Triệu chứng | Xem / sửa |
|---|---|
| `set HAYI_BACKEND_TAG to a backend commit sha` | `deploy/.env` thiếu tag: xem mục 2 |
| `manifest unknown` khi `pull` | commit đó chưa có image (CI chưa xanh, hoặc sai SHA / sai repo) |
| `denied` khi `pull` | package GHCR đang private: `docker login ghcr.io` với token `read:packages` |
| Lỗi `!reset` khi `up` | Docker Compose quá cũ (cần 2.24+): cài lại Docker như mục 1 |
| `storage-init` báo `not created` hoặc `expected 403` | `deploy/dc.sh logs storage-init seaweedfs`: khóa S3 trong `.env` phải khớp `deploy/s3.json`; identity `anonymous` chỉ được `Read:hayi-public` |
| Trình duyệt báo lỗi chứng chỉ | `deploy/dc.sh logs caddy`. Cổng 80/443 phải mở. Let's Encrypt giới hạn số chứng chỉ cho sslip.io: nếu bị chặn, dùng DuckDNS hoặc domain thật, sửa `HAYI_PUBLIC_HOST`, chạy lại `up` |
| `502` ngay sau khi `up` | các web chưa sẵn sàng: chờ `deploy/dc.sh ps` báo `healthy` |
| `backend` không `healthy` | `deploy/dc.sh logs backend`. Thiếu biến trong `.env` thì app dừng và ghi rõ biến nào |
| Backend bị kill (`Exited (137)`) | chạm trần RAM của container: `docker stats --no-stream`; tăng `HAYI_BACKEND_MEM_LIMIT` (mặc định `1536m`) trong `.env`. Máy 2 GB: đặt `900m` và `HAYI_MYSQL_BUFFER_POOL=256M`, thêm swap 4 GB |
| Upload ảnh lỗi | DevTools → Network, xem request tới `storage.<host>`: lỗi CORS hay 403 |

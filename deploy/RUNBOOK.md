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
| `backup.sh` / `restore.sh` | backup MySQL + file SeaweedFS mỗi đêm, giữ 7 ngày / khôi phục cả hai |
| `Caddyfile` | ba host; `flush_interval -1` để SSE không bị Caddy giữ lại |
| `deploy.sh` | đổi tag, `pull`, `up --wait`, smoke check, tự rollback về cặp tag tốt cuối cùng nếu lỗi (mục 7) |
| `deploy-detached.sh` | chạy `deploy.sh` tách khỏi phiên SSH, log vào `~/deploy-logs/` (mục 7) |
| `check-client-ip.sh` | kiểm tra backend thấy đúng IP client qua Caddy → customer-web (workflow deploy gọi) |
| `test/rollback-test.sh` | thử `deploy.sh` trên một stack giả (CI job "Deploy scripts") |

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

**Dữ liệu UAT (chỉ staging, BE #198):** trong `deploy/.env` đặt `HAYI_STAGING_SEED=true` và ba dòng
`HAYI_SEED_QR_*` (tài khoản nhận chuyển khoản thật của shop; mã ngân hàng theo danh sách VietQR, ví dụ `VCB`), rồi
`deploy/dc.sh up -d --wait`. Lúc khởi động backend tạo, nếu chưa có:

| Gì | Chi tiết |
|---|---|
| Branch `UAT-HCM` | `ACTIVE`, mở 07:00–21:00 mỗi ngày |
| Nhận tại quầy | slot 15 phút 07:30–20:30, đặt trước tối đa 7 ngày, 20 đơn/slot |
| Thanh toán | `PAY_AT_STORE` (mặc định) và `MANUAL_QR_TRANSFER` trả trước toàn bộ với người nhận trên; thiếu `HAYI_SEED_QR_*` thì QR tắt (log `WARN`) |
| Menu | danh mục "Cà phê", 3 món (M/L) đang bán ở Branch đó |
| Nhân viên | `uat.manager@`, `uat.counter@`, `uat.barista@uat.hayi.vn` (MANAGER / STAFF / BARISTA) |

Chạy lại không tạo trùng; cái gì đã có (sửa tay cũng vậy) thì giữ nguyên. Mật khẩu tạm của nhân viên **không** được
ghi ra đâu: Owner vào **Nhân viên → Đặt lại mật khẩu** cho từng người (mật khẩu hiện một lần). Seed xong thì đặt lại
`HAYI_STAGING_SEED=false`. Seed cần Owner đã có (mục trên); chưa có thì backend không khởi động và log nói rõ. Mỗi
bước (chi nhánh, nhận hàng, thanh toán, menu, nhân viên) ghi trọn hoặc không ghi gì: lỗi giữa chừng thì sửa nguyên nhân
(log nói bước nào) rồi khởi động lại, seed làm tiếp từ bước đó.

**Kiểm tra staging trước UAT:**

1. Bucket private: log `storage-init` có `anonymous GET 403 as expected` (ở trên).
2. ShedLock đã migrate và job đang chạy: mỗi job ghi một dòng (tên khóa) vào bảng `shedlock` ở lần chạy đầu.

   ```bash
   deploy/dc.sh exec mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" hayi_shop -e "SELECT name, locked_at FROM shedlock ORDER BY name"'
   ```

   Sau ~25 phút phải có đủ: `payment-expiry`, `payment-review-auto-cancel`, `outbox-relay`, `sold-out-reopen`
   (lần đầu sau 1 phút), `idempotency-cleanup` (5 phút), `orphan-file-cleanup` (10 phút), `storage-deletion-cleanup`
   (20 phút).
   `locked_at` mới = job vẫn chạy.
3. Luồng UAT bằng tay: đặt món (QR) → quét QR, chuyển khoản → báo đã chuyển → admin xác minh → xác nhận đơn →
   sẵn sàng → hoàn tất.

**Backup mỗi đêm** (`crontab -e`, thêm một dòng; sửa đường dẫn nếu user không phải `ubuntu`):

```text
0 3 * * * /home/ubuntu/hayi-shop-backend/deploy/backup.sh >> /home/ubuntu/backup/backup.log 2>&1
```

Mỗi lần chạy ghi hai file cùng một mốc giờ, giữ 7 ngày (BE #221):

| File | Nội dung |
|---|---|
| `hayi-<mốc>.sql.gz` | dump MySQL (shop vẫn chạy trong lúc dump) |
| `hayi-objects-<mốc>.tar.gz` | toàn bộ dữ liệu SeaweedFS: ảnh minh chứng thanh toán, minh chứng hoàn tiền, ảnh món |

Database được dump trước, file chép sau, nên sau khi khôi phục chỉ có thể dư file (không ai dùng), không bao giờ thiếu
file cho một dòng trong database. Lúc chép file, SeaweedFS **dừng vài giây** để bản chép nhất quán: upload trong lúc đó
báo lỗi (khách thử lại), phần còn lại của shop vẫn chạy; xong là SeaweedFS chạy lại, kể cả khi chép lỗi. Ngay sau khi
chạy lại, vài giây đầu đọc file có thể trả `500`, rồi hết. Backup trước mỗi lần deploy (mục 7) chỉ dump database.
Nếu có gì khởi động SeaweedFS giữa lúc chép (một deploy chạy `up -d` lúc 03:00), bản chép file bị bỏ và lần chạy báo
lỗi trong `backup.log` (bản dump vẫn giữ): chạy lại `deploy/backup.sh` khi deploy xong.

Chạy thử ngay một lần: `deploy/backup.sh`, rồi `ls -l ~/backup`. Bản backup nằm trên cùng máy: thỉnh thoảng chép về
máy bạn (`scp 'ubuntu@<ip>:backup/hayi-*' ./`), vì hỏng ổ là mất cả hai.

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

Bình thường việc này chạy tự động sau mỗi lần CI `main` xanh (mục 7); các bước tay dưới đây vẫn đúng khi cần.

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

**Không rollback về image backend dựng trước PR #209** (BE #195, merge `b06004e`): các image đó chưa có profile
`staging` (`docs/staging.md`), nên backend không khởi động với `SPRING_PROFILES_ACTIVE=staging` của
`compose.server.yaml`. Rollback tự động (mục 7) chỉ về cặp đã qua smoke check trên máy này, nên không gặp; khi đặt tag
bằng tay, chỉ chọn commit backend có chứa nó: `git merge-base --is-ancestor b06004e <sha định dùng>` trả 0.

## 5. Khôi phục một bản backup

```bash
ls -l ~/backup
```

```bash
deploy/restore.sh ~/backup/hayi-2026-12-29T0300Z.sql.gz
```

Script tự lấy luôn file `hayi-objects-<cùng mốc>.tar.gz` nằm cạnh bản dump (nếu có) và khôi phục **cả hai cùng lúc**:
đọc thử toàn bộ cả hai file (hỏng thì dừng, chưa đổi gì), hỏi xác nhận (gõ `RESTORE`), dừng backend và hai web, xóa database hiện tại, nạp bản dump, dừng SeaweedFS, thay toàn
bộ dữ liệu file bằng bản chép, rồi `up` lại. Mọi file upload sau mốc đó sẽ mất, cũng như mọi dữ liệu database.

- Chỉ khôi phục database, giữ nguyên file: `deploy/restore.sh <dump> none` (ví dụ bản backup trước deploy, vốn chỉ có
  database).
- Dùng một file khác: `deploy/restore.sh <dump> <hayi-objects-....tar.gz>`.
- Bản dump không có file objects đi kèm (backup trước deploy, hoặc bản cũ trước BE #221): script chỉ khôi phục
  database và nói rõ file được giữ nguyên.

**Kiểm tra sau khi khôi phục** (vài giây đầu đọc file có thể trả `500`, chờ chút rồi thử lại):

1. Mở admin → Payment Review (hoặc một đơn đã có minh chứng chuyển khoản) → mở ảnh minh chứng. Ảnh mở được
   nghĩa là signed URL đúng và file đã về, vì cả database lẫn file đều từ cùng một lần backup.
2. Mở shop: ảnh món hiện bình thường.
3. `deploy/dc.sh ps`: mọi service `running`.

Sang máy mới: cài theo mục 1 nhưng **chép `deploy/.env` và `deploy/s3.json` cũ** thay vì chạy `init-env.sh` (khóa S3 của
backend trong `.env` phải khớp `s3.json`), chép cả hai file backup, chạy `up`, rồi `restore.sh`.

## 6. Vận hành hằng ngày

| Việc | Lệnh |
|---|---|
| Trạng thái | `deploy/dc.sh ps` |
| Log | `deploy/dc.sh logs -f backend` (Ctrl+C để thoát) |
| Khởi động lại một service | `deploy/dc.sh restart backend` |
| Dừng cả stack (giữ dữ liệu) | `deploy/dc.sh down` (**không** thêm `-v`: `-v` xóa luôn database và ảnh) |
| RAM | `free -h`, `docker stats --no-stream` |

## 7. Deploy tự động từ GitHub Actions

Workflow `.github/workflows/deploy-staging.yml` (BE #197) SSH vào máy và chạy `deploy/deploy.sh`, làm đúng mục 3 và
mục 4 (trường hợp không có migration) một cách tự động. Script chạy **tách khỏi phiên SSH**
(`deploy/deploy-detached.sh`, log ở `~/deploy-logs/`, giữ 30 ngày): mất kết nối hay job bị huỷ thì deploy vẫn chạy
hết; workflow chỉ theo dõi log và đọc mã thoát. Mỗi lúc chỉ một deploy (khoá `deploy/.deploy-lock`; khoá của một lần
chạy đã chết được lấy lại tự động).

1. ghi tag mới vào `deploy/.env` (thay cả file một lần, không bao giờ ghi dở), `pull` image (tag chưa có image →
   dừng ngay, **không** đổi gì);
2. `deploy/backup.sh` với `HAYI_BACKUP_OBJECTS=0` (chỉ dump MySQL vào `~/backup`: migration không đụng tới file, và
   SeaweedFS không phải dừng giữa ngày; file có trong backup đêm; lỗi → dừng, không đổi gì). Stack phải đang chạy, nên
   lần khởi động đầu tiên vẫn làm tay theo mục 1;
3. `up -d --wait`, rồi smoke check từ trong mạng compose: backend readiness, customer-web và backoffice-web trả 2xx.
   Qua → ghi cặp tag vào `deploy/.deploy-last-good`, tạo lại container Caddy nếu `Caddyfile` đổi (file mount đơn lẻ:
   `git merge` thay file mới nên `caddy reload` vẫn đọc bản cũ), xoá image cũ, chỉ giữ cặp đang chạy và cặp tốt trước đó;
4. lỗi → quay về cặp trong `deploy/.deploy-last-good` (cặp **cuối cùng đã qua smoke check**, không phải cái đang ghi
   trong `.env`, nên một lần chạy bị ngắt giữa chừng không làm hỏng đích rollback; lần deploy tự động đầu tiên ghi
   cặp đang chạy vào file này trước khi đổi `.env`), `up` lại, smoke check lại. Log backend của bản lỗi **chỉ nằm trên
   máy** (`deploy/.deploy-failed-backend-<thời điểm>.log`, mode 600, giữ 30 ngày): log của Actions là public, còn log
   backend có thể chứa số điện thoại và mã OTP.
   Mã thoát: `0` xong; `1` đã rollback; `2` rollback cũng lỗi (vào máy xem ngay: `deploy/dc.sh ps`,
   `deploy/dc.sh logs backend`); `64` tham số sai hoặc `.env` thiếu dòng tag; `75` đang có deploy khác. `64`/`75`
   không đổi gì;
5. thêm một bước: từ runner gửi một lần đăng nhập sai tới `https://shop.<host>` với `X-Forwarded-For` giả, rồi kiểm tra
   backend ghi đúng IP của runner (không phải IP giả, không phải IP proxy). Sai → workflow đỏ, **không** rollback
   (đây là lỗi cấu hình proxy, không phải lỗi phiên bản).

**Khi nào chạy:** CI của backend xanh trên `main` (deploy SHA backend đó, giữ tag frontend); chạy tay ở Actions →
*Deploy staging* → *Run workflow* (nhập tag, bỏ trống = giữ tag đang chạy; nhập SHA cũ = rollback bằng tay); và
`repository_dispatch` loại `frontend-images-pushed` với `client_payload.frontend_tag`. Repo frontend chưa gửi sự
kiện này (cần một token có quyền trên repo backend): cho tới lúc đó, deploy frontend mới bằng cách chạy tay.

**Hàng chờ:** GitHub chỉ giữ **một** lần chạy đang chờ: một lần chạy mới hơn thay lần đang chờ (lần bị thay hiện
*cancelled*). Ví dụ một deploy frontend đang chờ sau một deploy khác có thể bị một deploy backend thay mất: chạy tay lại
với tag frontend đó.

Rollback tự động **không** lùi migration: bản mới đã chạy migration thì làm theo mục 4 (khôi phục backup) nếu cần.
`deploy/` trên máy luôn được cập nhật theo `main` (fast-forward) trước khi chạy, kể cả khi deploy một SHA cũ.

**Bạn phải thêm** (Settings → Environments → `staging`; workflow tự tạo environment ở lần chạy đầu, bạn có thể thêm
người duyệt sau). Nên đặt **Deployment branches and tags → Selected branches → `main`**: workflow sửa trên nhánh khác
khi đó không đọc được SSH key.

| Loại | Tên | Giá trị |
|---|---|---|
| Secret | `STAGING_SSH_HOST` | IP hoặc tên máy chủ |
| Secret | `STAGING_SSH_USER` | user SSH, ví dụ `ubuntu` (thuộc nhóm `docker`) |
| Secret | `STAGING_SSH_KEY` | private key **riêng cho deploy** (`ssh-keygen -t ed25519 -f hayi-deploy -N ''`; thêm `hayi-deploy.pub` vào `~/.ssh/authorized_keys` trên máy) |
| Secret | `STAGING_SSH_KNOWN_HOSTS` | kết quả của `ssh-keyscan -t ed25519 <host>` (kiểm tra fingerprint với máy trước) |
| Variable | `STAGING_PUBLIC_HOST` | như `HAYI_PUBLIC_HOST`, ví dụ `13-250-1-2.sslip.io`; thiếu thì bỏ qua bước kiểm tra IP |
| Variable | `STAGING_APP_DIR` | thư mục clone trên máy, tính từ home (mặc định `hayi-shop-backend`) |
| Secret | `STAGING_AWS_ACCESS_KEY_ID` | access key của IAM user `hayi-deploy` (AWS.md mục 5) |
| Secret | `STAGING_AWS_SECRET_ACCESS_KEY` | secret key của user đó |
| Variable | `STAGING_AWS_REGION` | region của EC2, ví dụ `ap-southeast-1` |
| Variable | `STAGING_SECURITY_GROUP_ID` | `sg-…` của security group `hayi-shop`; thiếu thì bỏ qua bước mở SSH |

**Cổng 22 cho runner:** security group chỉ cho SSH từ IP của bạn. Mỗi job mở cổng 22 cho đúng IP của runner (`/32`,
mô tả `hayi-deploy-run-<run id>`) bằng IAM user `hayi-deploy`, chỉ có quyền `ec2:AuthorizeSecurityGroupIngress` và
`ec2:RevokeSecurityGroupIngress` trên security group đó, rồi xoá rule ở bước *Close SSH* (luôn chạy, kể cả khi lỗi hay
bị huỷ). Cách tạo IAM user và policy: [AWS.md](AWS.md) mục 5. Bước *Close SSH* đỏ, hoặc runner chết giữa chừng →
rule còn lại: xoá tay trong EC2 → Security Groups. Máy không ở AWS: bỏ trống `STAGING_SECURITY_GROUP_ID` và tự mở
cổng 22 cho runner theo cách của nhà cung cấp.

Package GHCR đang public nên máy không cần token. Nếu chuyển sang private: `docker login ghcr.io` một lần trên máy
bằng token `read:packages` (mục 1); workflow không mang token này.

**Chạy thử (dry run):** chưa có `STAGING_SSH_HOST` thì mọi lần chạy chỉ kiểm tra tag và in lệnh sẽ chạy, rồi xanh.
Sau khi thêm secret: chạy tay một lần không nhập tag (deploy lại đúng tag đang chạy) để thử SSH và smoke check.

**Chạy tay trên máy** (cùng script): `deploy/deploy.sh --backend <sha> --frontend <sha>` (bỏ một tham số = giữ tag đó).
Nếu đã sửa tag trong `deploy/.env` bằng tay theo mục 3/4 thì lần deploy tự động sau vẫn rollback về
`deploy/.deploy-last-good`; xoá file đó nếu muốn lấy cặp trong `.env` làm đích rollback.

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
| Workflow deploy: `ssh: connect … timed out` | cổng 22 chưa mở cho runner: kiểm tra bước *Open SSH for this runner* đã chạy (có `STAGING_SECURITY_GROUP_ID`), đúng region và security group |
| Workflow deploy: `UnauthorizedOperation` ở bước *Open SSH* | policy của `hayi-deploy` sai ARN (region, account, `sg-…`): AWS.md mục 5 |
| Workflow deploy: bước *Close SSH* đỏ | rule `hayi-deploy-run-<run id>` còn trong security group: xoá tay |
| Workflow deploy: `Host key verification failed` | `STAGING_SSH_KNOWN_HOSTS` sai hoặc máy đổi key: chạy lại `ssh-keyscan`, kiểm tra fingerprint |
| Workflow deploy: `another deploy (pid …) is running` | một deploy khác (tay hoặc workflow) đang chạy: chờ xong rồi chạy lại; log ở `~/deploy-logs/` |
| Workflow deploy: `ended without a status` | `deploy.sh` bị kill (ví dụ máy khởi động lại): xem log mới nhất trong `~/deploy-logs/`, `deploy/dc.sh ps`, rồi chạy lại |
| Workflow deploy: `Not possible to fast-forward` | checkout trên máy có commit/sửa cục bộ: `git status` trên máy, trả về `main` |
| Workflow deploy: `client IP: backend saw …` | Caddy hoặc customer-web không chuyển đúng `X-Forwarded-For`, hoặc `HAYI_RATE_LIMIT_TRUSTED_PROXIES` sai (Decision AU3, W9) |

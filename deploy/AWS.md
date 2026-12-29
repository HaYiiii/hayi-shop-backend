# Deploy HaYi Shop lên AWS (một máy EC2)

Cả 5 service (MySQL, SeaweedFS, backend, customer-web, backoffice-web) chạy trên **một máy EC2 `t3.small`** ở
Singapore, có **Caddy** đứng trước để cấp HTTPS miễn phí (Let's Encrypt). Không cần Vercel, không cần domain trả phí.

```text
Internet ──443──▶ Caddy ──▶ shop.<host>    → customer-web ──/api──▶ backend ──▶ MySQL
                         ──▶ admin.<host>   → backoffice-web ─/api─▶ backend
                         ──▶ storage.<host> → SeaweedFS (trình duyệt PUT ảnh qua URL pre-signed)
```

- `<host>` mặc định là **sslip.io**, miễn phí, không cần đăng ký: IP `13.250.1.2` → `13-250-1-2.sslip.io`.
- Chỉ Caddy mở cổng (80/443); các service khác chỉ nằm trong mạng compose.
- Lúc khởi động, `storage-init` tạo hai bucket thẳng trên `seaweedfs:8333` rồi thoát (trạng thái `Exited (0)` là
  bình thường); backend không cần đi qua Caddy để khởi động.
- Image lấy từ GHCR (public, `linux/amd64`), nên máy phải là **x86_64**, không phải Arm/Graviton.

**Chi phí (ước tính, kiểm tra bằng AWS Pricing Calculator):** `t3.small` + 30 GB gp3 + IPv4 công khai ≈ $25–30/tháng.
Tài khoản mới có tối đa **$200 credit, Free plan dùng tối đa 6 tháng**; sau đó phải nâng cấp (trả tiền) hoặc dời đi.

**Giới hạn hiện tại:** backend chỉ khởi động với profile `local`: mã OTP đăng nhập của **khách hàng** (qua số điện
thoại) được **ghi vào log** thay vì gửi SMS. Hợp cho demo, staging nội bộ; chưa mở cho khách thật. Xem mã khi thử
đăng nhập như khách:

```bash
docker compose -f deploy/compose.yaml --env-file deploy/.env logs backend | grep "DEV OTP"
```

---

## 1. Tài khoản AWS

1. Trước khi đăng ký: **tắt VPN, iCloud Private Relay**, proxy. Dùng thẻ Visa/Mastercard thật, nhập địa chỉ đúng như
   ngân hàng giữ.
2. aws.amazon.com → **Create an AWS Account** → chọn **Free plan**.
3. Đăng nhập lại bằng root → góc phải tên tài khoản → **Security credentials** → **Assign MFA device** (app
   Authenticator).
4. **Billing and Cost Management → Budgets → Create budget** → *Monthly cost budget*, số tiền $20, email cảnh báo
   của bạn. Tạo thêm một cái $100. AWS gửi mail khi chi tiêu (kể cả trừ vào credit) chạm ngưỡng.
5. Góc phải trên chọn region **Asia Pacific (Singapore) ap-southeast-1**. Mọi bước sau làm trong region này.

## 2. Tạo máy EC2

**EC2 → Instances → Launch instances**:

| Ô | Chọn |
|---|---|
| Name | `hayi-shop` |
| Application and OS Images | **Ubuntu** → *Ubuntu Server 24.04 LTS*, Architecture **64-bit (x86)** |
| Instance type | **t3.small** |
| Key pair | *Create new key pair* → tên `hayi-shop`, RSA, `.pem` → tải về, giữ kỹ (mất là không SSH được) |
| Network settings → Edit | *Create security group*; rule có sẵn **SSH** đổi Source thành **My IP**; *Add security group rule* **HTTP** (80) Source *Anywhere*; thêm **HTTPS** (443) Source *Anywhere* |
| Configure storage | **30** GiB, **gp3** |

→ **Launch instance**.

**IP cố định:** **EC2 → Elastic IPs → Allocate Elastic IP address → Allocate**, chọn IP vừa cấp → **Actions →
Associate Elastic IP address** → Instance `hayi-shop` → **Associate**. Ghi lại IP này (ví dụ `13.250.1.2`): host
của bạn là `13-250-1-2.sslip.io`.

> IP công khai bị tính phí cả khi máy tắt. Khi bỏ hẳn: *Disassociate* rồi *Release* Elastic IP.

## 3. Cài máy

Trên máy của bạn (Mac):

```bash
chmod 400 ~/Downloads/hayi-shop.pem
```

```bash
ssh -i ~/Downloads/hayi-shop.pem ubuntu@13.250.1.2
```

Trên EC2 (từ đây trở đi):

```bash
sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile && echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

```bash
curl -fsSL https://get.docker.com | sudo sh && sudo usermod -aG docker ubuntu
```

Thoát (`exit`) rồi SSH vào lại để nhóm `docker` có hiệu lực. Kiểm tra: `docker run --rm hello-world`.

```bash
git clone https://github.com/HaYiiii/hayi-shop-backend.git ~/hayi-shop-backend
```

> Khi PR thêm `deploy/` chưa merge vào `main`, thêm `-b chore/deploy-compose` vào lệnh clone.

## 4. Sinh secret

```bash
cd ~/hayi-shop-backend && deploy/init-env.sh 13-250-1-2.sslip.io <email-cua-ban>
```

Script tạo `deploy/.env` và `deploy/s3.json` với mật khẩu MySQL, khóa ký JWT, khóa MFA, khóa S3 ngẫu nhiên, rồi in ra
**mật khẩu tạm của Owner**: chép lại. Script không bao giờ ghi đè file đã có.

**Sao lưu `deploy/.env` ra chỗ an toàn** (trình quản lý mật khẩu): mất `HAYI_SECURITY_MFA_ENCRYPTION_KEY` là mọi
TOTP đã đăng ký không dùng được nữa; mất mật khẩu MySQL là không vào được dữ liệu.

```bash
cat deploy/.env
```

## 5. Chạy

```bash
docker compose -f deploy/compose.yaml -f deploy/compose.aws.yaml --env-file deploy/.env up -d --wait
```

Lần đầu mất vài phút (kéo image, chạy migration, Caddy lấy chứng chỉ). Kiểm tra:

```bash
docker compose -f deploy/compose.yaml -f deploy/compose.aws.yaml --env-file deploy/.env ps
```

Mọi service `running`/`healthy`. Mở trình duyệt:

- Khách: `https://shop.13-250-1-2.sslip.io`
- Backoffice: `https://admin.13-250-1-2.sslip.io`

## 6. Đăng nhập lần đầu (Owner)

1. Vào trang backoffice, đăng nhập bằng email + mật khẩu tạm ở bước 4.
2. App bắt **đổi mật khẩu** ngay (Decision K3), rồi **đăng ký TOTP**: quét mã QR bằng app Authenticator (Google
   Authenticator, 1Password…) và lưu mã khôi phục. Từ lần sau, đăng nhập = email + mật khẩu + mã TOTP.
3. Xóa hai dòng `HAYI_BOOTSTRAP_OWNER_EMAIL` / `HAYI_BOOTSTRAP_OWNER_PASSWORD` trong `deploy/.env` (`nano
   deploy/.env`), rồi chạy lại lệnh `up` ở bước 5.

## 7. Vận hành

**Cập nhật lên bản mới nhất của `main`:**

```bash
cd ~/hayi-shop-backend && git pull
```

```bash
docker compose -f deploy/compose.yaml -f deploy/compose.aws.yaml --env-file deploy/.env pull
```

Rồi chạy lại lệnh `up` ở bước 5. Flyway tự chạy migration mới. Ghim một bản cụ thể: đặt `HAYI_BACKEND_TAG` /
`HAYI_FRONTEND_TAG` trong `.env` thành SHA của commit.

**Xem log:** `docker compose -f deploy/compose.yaml --env-file deploy/.env logs -f backend` (Ctrl+C để thoát).

**Backup MySQL mỗi đêm** (`mkdir -p ~/backup`, rồi `crontab -e`, thêm một dòng):

```text
0 3 * * * cd /home/ubuntu/hayi-shop-backend && docker compose -f deploy/compose.yaml --env-file deploy/.env exec -T mysql sh -c 'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction hayi_shop' | gzip > /home/ubuntu/backup/hayi-$(date +\%F).sql.gz
```

Thỉnh thoảng tải về máy bạn: `scp -i ~/Downloads/hayi-shop.pem 'ubuntu@13.250.1.2:backup/*' ./`.

**Trước khi hết Free plan:** quyết định nâng cấp hay dời đi; lấy backup ra trước. Dừng hẳn: *Terminate* instance,
*Release* Elastic IP, xóa volume còn lại.

## Gặp lỗi

| Triệu chứng | Xem / sửa |
|---|---|
| Trình duyệt báo lỗi chứng chỉ, trang không mở | `docker compose ... logs caddy`. Cổng 80/443 phải mở trong security group. Let's Encrypt giới hạn số chứng chỉ cho sslip.io: nếu bị chặn, dùng DuckDNS (miễn phí) hoặc domain thật, sửa `HAYI_PUBLIC_HOST` trong `.env`, chạy lại `up` |
| `backend` không `healthy` | `docker compose ... logs backend`. Thiếu biến trong `.env` thì app dừng và ghi rõ biến nào |
| Backend bị kill (`Exited (137)`) | thiếu RAM: kiểm tra swap (`free -h`); thử `HAYI_BACKEND_MEM_LIMIT=1100m` trong `.env`, hoặc nâng lên `t3.medium` (tốn credit gấp đôi) |
| `backend` không khởi động, `storage-init` báo `bucket ... not created` | `docker compose ... logs storage-init seaweedfs`: khóa S3 trong `.env` phải khớp `deploy/s3.json` |
| Lỗi `!reset` khi chạy `up` | Docker Compose quá cũ (cần 2.24+): cài lại Docker bằng lệnh ở bước 3 |
| Upload ảnh lỗi | mở DevTools → Network xem request tới `storage.<host>`; báo lại lỗi CORS/403 |
| SSH không vào được | IP của bạn đổi: sửa rule SSH trong security group về *My IP* mới |

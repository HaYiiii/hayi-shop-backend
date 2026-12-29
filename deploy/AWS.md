# Deploy HaYi Shop lên AWS (một máy EC2)

Cả 5 service (MySQL, SeaweedFS, backend, customer-web, backoffice-web) chạy trên **một máy EC2 `t3.medium`** (2 vCPU, 4 GB, x86_64) ở
Singapore, có **Caddy** đứng trước để cấp HTTPS miễn phí (Let's Encrypt). Không cần Vercel, không cần domain trả phí. Phần chung cho mọi máy chủ: [RUNBOOK.md](RUNBOOK.md).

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

**Chi phí (ước tính, kiểm tra bằng AWS Pricing Calculator):** `t3.medium` (~$38) + 30 GB gp3 (~$3) + IPv4 công khai (~$4) ≈ $45/tháng.
Tài khoản mới có tối đa **$200 credit** (đủ khoảng 4 tháng ở mức này), **Free plan dùng tối đa 6 tháng**; hết credit hoặc hết hạn thì phải nâng cấp (trả tiền) hoặc dời đi.

**Giới hạn hiện tại:** backend chạy profile `staging`: mã OTP đăng nhập của **khách hàng** (qua số điện
thoại) được **ghi vào log** thay vì gửi SMS. Hợp cho demo, staging nội bộ; chưa mở cho khách thật. Xem mã khi thử
đăng nhập như khách:

```bash
deploy/dc.sh logs backend | grep "DEV OTP"
```

---

## 1. Tài khoản AWS

1. Trước khi đăng ký: **tắt VPN, iCloud Private Relay**, proxy. Dùng thẻ Visa/Mastercard thật, nhập địa chỉ đúng như
   ngân hàng giữ.
2. aws.amazon.com → **Create an AWS Account** → chọn **Free plan**.
3. Đăng nhập lại bằng root → góc phải tên tài khoản → **Security credentials** → **Assign MFA device** (app
   Authenticator).
4. **Billing and Cost Management → Budgets → Create budget** → *Monthly cost budget*, số tiền $50, email cảnh báo
   của bạn. AWS gửi mail khi chi tiêu (kể cả trừ vào credit) chạm ngưỡng.
5. Góc phải trên chọn region **Asia Pacific (Singapore) ap-southeast-1**. Mọi bước sau làm trong region này.

## 2. Tạo máy EC2

**EC2 → Instances → Launch instances**:

| Ô | Chọn |
|---|---|
| Name | `hayi-shop` |
| Application and OS Images | **Ubuntu** → *Ubuntu Server 24.04 LTS*, Architecture **64-bit (x86)** |
| Instance type | **t3.medium** |
| Key pair | *Create new key pair* → tên `hayi-shop`, RSA, `.pem` → tải về, giữ kỹ (mất là không SSH được) |
| Network settings → Edit | *Create security group* `hayi-shop`, đúng ba rule inbound: **SSH** (22) Source **My IP** (chỉ IP của admin, không bao giờ *Anywhere*; deploy tự động mở tạm cho IP của runner, xem mục 5); **HTTP** (80) Source *Anywhere*; **HTTPS** (443) Source *Anywhere*. Không mở cổng nào khác |
| Configure storage | **30** GiB, **gp3** (root volume) |

→ **Launch instance**.

**IP cố định:** **EC2 → Elastic IPs → Allocate Elastic IP address → Allocate**, chọn IP vừa cấp → **Actions →
Associate Elastic IP address** → Instance `hayi-shop` → **Associate**. Ghi lại IP này (ví dụ `13.250.1.2`): host
của bạn là `13-250-1-2.sslip.io`.

> IP công khai bị tính phí cả khi máy tắt. Khi bỏ hẳn: *Disassociate* rồi *Release* Elastic IP.

## 3. Cài và chạy

Trên máy của bạn (Mac):

```bash
chmod 400 ~/Downloads/hayi-shop.pem
```

```bash
ssh -i ~/Downloads/hayi-shop.pem ubuntu@13.250.1.2
```

Rồi làm theo [RUNBOOK.md](RUNBOOK.md) mục 1 trên EC2. Security group ở bước 2 đã là tường lửa, nên bỏ qua `ufw`.
Host của bạn là `13-250-1-2.sslip.io` (IP Elastic, dấu chấm thành gạch ngang).

Nâng cấp, rollback, khôi phục backup, xử lý lỗi: các mục sau của [RUNBOOK.md](RUNBOOK.md).

## 4. Riêng AWS

- Chép backup về máy bạn: `scp -i ~/Downloads/hayi-shop.pem 'ubuntu@13.250.1.2:backup/*.sql.gz' ./`.
- SSH không vào được: IP của bạn đổi, sửa rule SSH trong security group về *My IP* mới.
- Tiết kiệm credit: `t3.small` (2 GB, ~$19/tháng) cũng chạy được với `HAYI_BACKEND_MEM_LIMIT=900m`, `HAYI_MYSQL_BUFFER_POOL=256M` và swap 4 GB, nhưng sát giới hạn RAM.
- **Trước khi hết Free plan:** quyết định nâng cấp hay dời đi; lấy backup ra trước. Dừng hẳn: *Terminate* instance,
  *Release* Elastic IP, xóa volume còn lại.

## 5. Cho GitHub Actions mở SSH tạm thời (deploy tự động)

Security group vẫn chỉ mở cổng 22 cho IP của bạn. Mỗi lần deploy, workflow `deploy-staging` tự thêm một rule SSH cho
**đúng IP của runner** (`/32`, mô tả `hayi-deploy-run-<run id>`), rồi xoá rule đó ở bước cuối, kể cả khi deploy lỗi
hoặc bị huỷ (quyết định của bạn trên PR #233). Muốn vậy cần một IAM user chỉ được làm đúng hai việc đó trên đúng
security group `hayi-shop`.

1. EC2 → Security Groups → `hayi-shop`: chép **Security group ID** (`sg-…`) và region (ví dụ `ap-southeast-1`); lấy
   Account ID ở góc phải trên.
2. IAM → Policies → *Create policy* → JSON, thay `<region>`, `<account-id>`, `<sg-id>`; tên `hayi-deploy-ssh-rule`:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Action": ["ec2:AuthorizeSecurityGroupIngress", "ec2:RevokeSecurityGroupIngress"],
         "Resource": "arn:aws:ec2:<region>:<account-id>:security-group/<sg-id>"
       }
     ]
   }
   ```

   Không thêm quyền nào khác (không `ec2:*`, không `Describe*`): workflow không cần.
3. IAM → Users → *Create user* `hayi-deploy`, **không** cho vào Console, *Attach policies directly* →
   `hayi-deploy-ssh-rule`. Mở user → *Security credentials* → *Create access key* → *Application running outside AWS*.
   Chép Access key ID và Secret access key **một lần** vào GitHub (bảng dưới), không lưu ở đâu khác.
4. GitHub → repo backend → Settings → Environments → `staging`:

   | Loại | Tên | Giá trị |
   |---|---|---|
   | Secret | `STAGING_AWS_ACCESS_KEY_ID` | Access key ID của `hayi-deploy` |
   | Secret | `STAGING_AWS_SECRET_ACCESS_KEY` | Secret access key |
   | Variable | `STAGING_AWS_REGION` | region của EC2, ví dụ `ap-southeast-1` |
   | Variable | `STAGING_SECURITY_GROUP_ID` | `sg-…` của `hayi-shop` |

   Thiếu `STAGING_SECURITY_GROUP_ID` thì workflow bỏ qua bước mở SSH (dùng khi SSH vào được bằng cách khác).

**Kiểm tra sau mỗi lần chạy:** security group chỉ còn rule SSH của bạn. Nếu runner chết giữa chừng, bước xoá không
chạy được và rule `hayi-deploy-run-<run id>` còn lại: xoá tay trong EC2 → Security Groups → *Edit inbound rules*.
Bước xoá báo lỗi trong workflow cũng có nghĩa như vậy.

**Xoay khoá:** IAM → `hayi-deploy` → tạo access key mới, cập nhật hai secret, rồi *Deactivate* và xoá key cũ. Lộ key thì
người có nó chỉ mở/đóng được rule của security group này, nhưng vẫn phải xoá key ngay.

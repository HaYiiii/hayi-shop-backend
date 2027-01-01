-- BE #229: in-app templates of the payment reminders PAYMENT_EXPIRING (Decision BM2, Customer) and
-- PAYMENT_REVIEW_REMINDER (Decision BM3, Staff) (Notification §14.8, BM1), copy as approved in mockup D3m (backoffice
-- screen 50, 2026-12-31). Values come formatted: {{amount}} as "115.000 ₫", {{expiresAt}} / {{reportedAt}} HH:mm in
-- the Branch's time.
INSERT INTO ntf_notification_template
  (id, notification_type, channel, locale, version_no, subject_template, body_template, status, created_at)
VALUES
  (UNHEX('019B7A0000007A2E8D4C000000000004'), 'PAYMENT_EXPIRING', 'IN_APP', 'vi-VN', 1,
   'Mã QR của đơn {{orderCode}} sắp hết hạn', 'Còn khoảng 5 phút. Chuyển {{amount}} trước {{expiresAt}} để giữ đơn.',
   'ACTIVE', UTC_TIMESTAMP(6)),
  (UNHEX('019B7A0000007A2E8D4C000000000005'), 'PAYMENT_REVIEW_REMINDER', 'IN_APP', 'vi-VN', 1,
   'Chuyển khoản của đơn {{orderCode}} chờ kiểm tra 10 phút',
   '{{amount}} · khách báo đã chuyển lúc {{reportedAt}}. Mở để xác minh.', 'ACTIVE', UTC_TIMESTAMP(6));

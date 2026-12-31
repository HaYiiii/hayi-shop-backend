-- BE #227: in-app templates of the Customer order notices ORDER_CONFIRMED and ORDER_CANCELLED (Notification §14.8),
-- copy as approved in mockup D3m (backoffice screen 50, 2026-12-31). Values come formatted: {{pickupTime}} HH:mm in the
-- Branch's time, {{cancelReason}} the Customer-facing label, never the code; no amount (Decision G6).
INSERT INTO ntf_notification_template
  (id, notification_type, channel, locale, version_no, subject_template, body_template, status, created_at)
VALUES
  (UNHEX('019B6E2A00007A2E8D4C000000000002'), 'ORDER_CONFIRMED', 'IN_APP', 'vi-VN', 1,
   'Đơn {{orderCode}} đã được xác nhận', 'Tiệm đang chuẩn bị. Giờ lấy dự kiến {{pickupTime}} tại {{branchName}}.',
   'ACTIVE', UTC_TIMESTAMP(6)),
  (UNHEX('019B6E2A00007A2E8D4C000000000003'), 'ORDER_CANCELLED', 'IN_APP', 'vi-VN', 1,
   'Đơn {{orderCode}} đã bị huỷ',
   'Lý do: {{cancelReason}}. Khoản đã trả (nếu có) sẽ được hoàn, xem chi tiết trong đơn.', 'ACTIVE',
   UTC_TIMESTAMP(6));

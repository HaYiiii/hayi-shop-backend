-- BE #227: in-app templates of the Customer order notices ORDER_CONFIRMED and ORDER_CANCELLED (Notification §14.8).
-- {{refundNote}} is empty, or one sentence when the paid money will be refunded (Decision G6); never an amount.
INSERT INTO ntf_notification_template
  (id, notification_type, channel, locale, version_no, subject_template, body_template, status, created_at)
VALUES
  (UNHEX('019B6E2A00007A2E8D4C000000000002'), 'ORDER_CONFIRMED', 'IN_APP', 'vi-VN', 1,
   'Đơn {{orderCode}} đã được xác nhận', '{{branchName}} đã nhận đơn và sẽ chuẩn bị cho bạn.', 'ACTIVE',
   UTC_TIMESTAMP(6)),
  (UNHEX('019B6E2A00007A2E8D4C000000000003'), 'ORDER_CANCELLED', 'IN_APP', 'vi-VN', 1,
   'Đơn {{orderCode}} đã bị huỷ', 'Đơn của bạn tại {{branchName}} đã bị huỷ.{{refundNote}}', 'ACTIVE',
   UTC_TIMESTAMP(6));

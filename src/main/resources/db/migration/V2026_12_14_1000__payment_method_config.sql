-- Payment method config per Branch (ERD 09-payment, API 05 §3.5, BE #157).
-- A Branch without a row uses the defaults: PAY_AT_STORE enabled, MANUAL_QR_TRANSFER disabled.
CREATE TABLE pay_payment_method_config (
  id                     BINARY(16)   NOT NULL,
  branch_id              BINARY(16)   NOT NULL,
  method                 VARCHAR(32)  NOT NULL,
  order_type             VARCHAR(32)  NULL,           -- NULL = mọi loại; GROUP có thể khác (README O5)
  is_enabled             TINYINT(1)   NOT NULL DEFAULT 1,
  prepayment_requirement VARCHAR(32)  NOT NULL,
  deposit_type           VARCHAR(32)  NULL,           -- FIXED | PERCENTAGE (PARTIAL)
  deposit_value          BIGINT       NULL,           -- VND hoặc basis point (PERCENTAGE: 10000 = 100%)
  due_minutes            INT          NULL,           -- paymentDueAt = placedAt + due_minutes
  review_grace_minutes   INT          NULL,
  transaction_ttl_minutes INT         NULL,
  qr_receiver_info       JSON         NULL,           -- số TK, ngân hàng, tên chủ TK
  created_at             DATETIME(6)  NOT NULL,
  updated_at             DATETIME(6)  NOT NULL,
  version                BIGINT       NOT NULL DEFAULT 0,
  order_type_key         VARCHAR(32) AS (COALESCE(order_type, '*')) STORED,
  PRIMARY KEY (id),
  UNIQUE KEY uk_pay_payment_method_config__branch_method_type (branch_id, method, order_type_key)
);

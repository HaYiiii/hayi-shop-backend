-- Payment transactions (ERD 09-payment, BE #158); QR transactions are created from BE #159 on.
CREATE TABLE pay_payment_transaction (
  id                    BINARY(16)   NOT NULL,
  payment_id            BINARY(16)   NOT NULL,
  transaction_code      VARCHAR(32)  NOT NULL,        -- nội dung chuyển khoản QR để đối soát
  method                VARCHAR(32)  NOT NULL,
  amount                BIGINT       NOT NULL,
  status                VARCHAR(32)  NOT NULL,        -- CREATED | PENDING | CUSTOMER_REPORTED | PROCESSING | SUCCEEDED | FAILED | EXPIRED | CANCELLED | REVERSED
  provider_reference    VARCHAR(128) NULL,            -- mã giao dịch ngân hàng (dedup)
  evidence_object_id    BINARY(16)   NULL,            -- → sto_stored_object (PRIVATE)
  customer_reported_at  DATETIME(6)  NULL,
  verified_at           DATETIME(6)  NULL,
  verified_by_user_id   BINARY(16)   NULL,
  expires_at            DATETIME(6)  NULL,            -- tách khỏi payment_due_at
  failure_reason        VARCHAR(255) NULL,
  created_at            DATETIME(6)  NOT NULL,
  updated_at            DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_pay_payment_transaction__code (transaction_code),
  UNIQUE KEY uk_pay_payment_transaction__method_reference (method, provider_reference),
  KEY ix_pay_payment_transaction__payment_status (payment_id, status),
  KEY ix_pay_payment_transaction__status_expires (status, expires_at),
  CONSTRAINT fk_pay_payment_transaction__payment_id FOREIGN KEY (payment_id) REFERENCES pay_payment (id),
  CONSTRAINT ck_pay_payment_transaction__amount CHECK (amount > 0)
);

-- Refund của Payment (Payment §9.9, ERD 09 `pay_refund`, BE #184)
CREATE TABLE pay_refund (
  id                  BINARY(16)   NOT NULL,
  payment_id          BINARY(16)   NOT NULL,
  refund_code         VARCHAR(32)  NOT NULL,
  amount              BIGINT       NOT NULL,
  status              VARCHAR(32)  NOT NULL,          -- REQUESTED | APPROVED | PROCESSING | COMPLETED | FAILED | CANCELLED
  method              VARCHAR(32)  NOT NULL,          -- MANUAL_BANK_TRANSFER | CASH (Decision BK2)
  reason_code         VARCHAR(64)  NOT NULL,          -- CUSTOMER_REQUEST | OVERPAYMENT | OUT_OF_STOCK | STORE_ISSUE | OTHER (BK1) | ORDER_CANCELLED (SYSTEM, G6)
  reason_text         VARCHAR(500) NULL,
  provider_reference  VARCHAR(128) NULL,
  evidence_object_id  BINARY(16)   NULL,
  requested_by_user_id BINARY(16)  NULL,              -- NULL = SYSTEM (G6)
  approved_by_user_id BINARY(16)   NULL,
  approved_at         DATETIME(6)  NULL,
  completed_at        DATETIME(6)  NULL,              -- ngày ghi nhận Refund cho Report (§15.4)
  created_at          DATETIME(6)  NOT NULL,
  updated_at          DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_pay_refund__refund_code (refund_code),
  KEY ix_pay_refund__payment_status (payment_id, status),
  KEY ix_pay_refund__completed_at (completed_at),
  CONSTRAINT fk_pay_refund__payment_id FOREIGN KEY (payment_id) REFERENCES pay_payment (id),
  CONSTRAINT ck_pay_refund__amount CHECK (amount > 0)
);

-- Payment obligation of an Order (ERD 09-payment, Payment §9.5–9.6). S5 opens PAY_AT_STORE payments only;
-- transactions, refunds, holds and method configs come with S7/S8. DDL copied from canonical
-- docs/architecture/erd/09-payment.md.

CREATE TABLE pay_payment (
  id                          BINARY(16)  NOT NULL,
  order_id                    BINARY(16)  NOT NULL,   -- → ord_order
  branch_id                   BINARY(16)  NOT NULL,
  payer_customer_id           BINARY(16)  NOT NULL,   -- GROUP: Host (HOST_PAYS_ALL)
  payment_method              VARCHAR(32) NOT NULL,   -- PAY_AT_STORE | COD | MANUAL_QR_TRANSFER
  prepayment_requirement      VARCHAR(32) NOT NULL,   -- NOT_REQUIRED | FULL_PREPAYMENT_REQUIRED | PARTIAL_PREPAYMENT_REQUIRED
  payable_amount              BIGINT      NOT NULL,   -- committed từ Order; Payment không reprice
  required_prepayment_amount  BIGINT      NOT NULL DEFAULT 0,
  paid_amount                 BIGINT      NOT NULL DEFAULT 0,   -- Σ transaction SUCCEEDED
  refunded_amount             BIGINT      NOT NULL DEFAULT 0,   -- Σ refund COMPLETED
  settlement_status           VARCHAR(32) NOT NULL,   -- UNPAID | PARTIALLY_PAID | PAID | PARTIALLY_REFUNDED | REFUNDED | CANCELLED
  workflow_state              VARCHAR(32) NOT NULL DEFAULT 'NONE', -- NONE | PENDING_VERIFICATION | REVIEW_REQUIRED
  payment_due_at              DATETIME(6) NULL,
  review_required_at          DATETIME(6) NULL,
  review_expires_at           DATETIME(6) NULL,       -- hết hạn review → request Order cancellation
  cancelled_at                DATETIME(6) NULL,
  created_at                  DATETIME(6) NOT NULL,
  updated_at                  DATETIME(6) NOT NULL,
  version                     BIGINT      NOT NULL DEFAULT 0,
  verified_net_paid_amount    BIGINT AS (paid_amount - refunded_amount) STORED,  -- Payment §9.12
  PRIMARY KEY (id),
  UNIQUE KEY uk_pay_payment__order_id (order_id),
  KEY ix_pay_payment__branch_workflow (branch_id, workflow_state, payment_due_at),
  KEY ix_pay_payment__due (settlement_status, payment_due_at),
  KEY ix_pay_payment__review_expires (workflow_state, review_expires_at),
  CONSTRAINT ck_pay_payment__amounts CHECK (
    payable_amount >= 0 AND required_prepayment_amount >= 0 AND required_prepayment_amount <= payable_amount
    AND paid_amount >= 0 AND refunded_amount >= 0 AND refunded_amount <= paid_amount)
);

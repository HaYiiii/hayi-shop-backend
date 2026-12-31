-- Shop expense ledger (ERD 17-expense, Expense §16B, Decision BO).
-- DDL copied from canonical docs/architecture/erd/17-expense.md.

CREATE TABLE exp_expense_entry (
  id                 BINARY(16)    NOT NULL,
  branch_id          BINARY(16)    NULL,              -- NULL = chi chung toàn quán
  paid_on            DATE          NOT NULL,          -- ngày Asia/Ho_Chi_Minh
  category           VARCHAR(32)   NOT NULL,          -- INGREDIENT | SUPPLIES | EQUIPMENT | SERVICE | LABOR | OTHER
  amount             BIGINT        NOT NULL,          -- VND
  vendor_name        VARCHAR(160)  NULL,
  note               VARCHAR(500)  NULL,
  receipt_object_id  BINARY(16)    NULL,              -- → sto_stored_object (EXPENSE_RECEIPT)
  source             VARCHAR(32)   NOT NULL,          -- MANUAL | INVENTORY_RECEIPT
  source_id          BINARY(16)    NULL,              -- → inv_stock_transaction khi INVENTORY_RECEIPT
  status             VARCHAR(32)   NOT NULL,          -- ACTIVE | VOIDED
  void_reason        VARCHAR(500)  NULL,
  voided_by_user_id  BINARY(16)    NULL,
  voided_at          DATETIME(6)   NULL,
  created_by_user_id BINARY(16)    NULL,              -- NULL khi hệ thống tạo
  created_at         DATETIME(6)   NOT NULL,
  updated_at         DATETIME(6)   NOT NULL,
  version            BIGINT        NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_exp_expense_entry__source (source_id, category),
  KEY ix_exp_expense_entry__paid_on (paid_on, status),
  KEY ix_exp_expense_entry__branch_paid_on (branch_id, paid_on),
  CONSTRAINT ck_exp_expense_entry__amount CHECK (amount > 0)
);

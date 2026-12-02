-- Preparation Checklist per Order, one row per cup (Staff Ops §16.5, API 04 §3.4). Checklist ≠ OrderItem status.
-- DDL copied from canonical docs/architecture/erd/04-staff-operations.md.

CREATE TABLE stf_preparation_checklist (
  id                   BINARY(16)   NOT NULL,
  order_id             BINARY(16)   NOT NULL,         -- → ord_order
  branch_id            BINARY(16)   NOT NULL,
  status               VARCHAR(32)  NOT NULL,         -- NOT_STARTED | IN_PROGRESS | DONE
  overridden_by_user_id BINARY(16)  NULL,             -- privileged override (permission + reason + audit)
  override_reason      VARCHAR(255) NULL,
  completed_at         DATETIME(6)  NULL,
  created_at           DATETIME(6)  NOT NULL,
  updated_at           DATETIME(6)  NOT NULL,
  version              BIGINT       NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_stf_preparation_checklist__order_id (order_id),
  KEY ix_stf_preparation_checklist__branch_status (branch_id, status)
);

CREATE TABLE stf_preparation_checklist_item (
  id                BINARY(16)  NOT NULL,
  checklist_id      BINARY(16)  NOT NULL,
  order_item_id     BINARY(16)  NOT NULL,             -- → ord_order_item
  unit_index        INT         NOT NULL DEFAULT 1,   -- one tick per cup when quantity > 1
  status            VARCHAR(32) NOT NULL,             -- NOT_STARTED | IN_PROGRESS | DONE
  done_by_staff_id  BINARY(16)  NULL,
  done_at           DATETIME(6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_stf_preparation_checklist_item__item_unit (checklist_id, order_item_id, unit_index),
  CONSTRAINT fk_stf_preparation_checklist_item__checklist_id FOREIGN KEY (checklist_id) REFERENCES stf_preparation_checklist (id)
);

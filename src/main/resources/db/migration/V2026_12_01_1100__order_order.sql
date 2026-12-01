-- Order (ERD 07-order, Order §7.1–7.5, Decision C, E, BA1). S5 Create Order uses the order, its items with their
-- options and the status history; discounts, revisions and allocations come with later slices.
-- DDL copied from canonical docs/architecture/erd/07-order.md.

CREATE TABLE ord_order (
  id                       BINARY(16)   NOT NULL,
  order_code               VARCHAR(32)  NOT NULL,     -- globally unique, immutable, không PII (README O1)
  order_type               VARCHAR(32)  NOT NULL,     -- INDIVIDUAL | GROUP
  source                   VARCHAR(32)  NOT NULL,     -- CUSTOMER_WEB | ADMIN | STAFF (MVP)
  customer_id              BINARY(16)   NOT NULL,     -- GROUP: Host
  branch_id                BINARY(16)   NOT NULL,
  group_order_session_id   BINARY(16)   NULL,         -- → grp_group_order_session
  status                   VARCHAR(32)  NOT NULL,     -- PENDING | CONFIRMED | PREPARING | READY | DELIVERING | COMPLETED | CANCELLED

  -- Fulfillment selection snapshot
  fulfillment_type         VARCHAR(32)  NOT NULL,     -- PICKUP | DELIVERY
  fulfillment_timing       VARCHAR(32)  NOT NULL,     -- SCHEDULED | ASAP
  requested_date           DATE         NOT NULL,     -- giờ địa phương
  slot_start_time          TIME         NULL,
  slot_end_time            TIME         NULL,
  requested_start_at       DATETIME(6)  NOT NULL,     -- UTC, để sort/filter
  capacity_claim_id        BINARY(16)   NULL,         -- → ful_capacity_claim
  recipient_name           VARCHAR(128) NOT NULL,
  recipient_phone          VARCHAR(20)  NOT NULL,
  delivery_address_snapshot JSON        NULL,         -- milestone Delivery
  delivery_zone_id         BINARY(16)   NULL,
  customer_note            VARCHAR(500) NULL,

  -- Price snapshot (VND) — Cart §6.5
  gross_product_subtotal   BIGINT       NOT NULL,
  product_discount_total   BIGINT       NOT NULL DEFAULT 0,
  order_discount_total     BIGINT       NOT NULL DEFAULT 0,
  delivery_fee             BIGINT       NOT NULL DEFAULT 0,
  delivery_discount_total  BIGINT       NOT NULL DEFAULT 0,
  grand_total              BIGINT       NOT NULL,
  coupon_code              VARCHAR(64)  NULL,

  self_cancel_deadline     DATETIME(6)  NULL,         -- UTC, snapshot lúc tạo (Decision BA1); NULL = không cutoff
  current_revision_no      INT          NOT NULL DEFAULT 0,
  placed_at                DATETIME(6)  NOT NULL,
  confirmed_at             DATETIME(6)  NULL,
  preparing_started_at     DATETIME(6)  NULL,
  ready_at                 DATETIME(6)  NULL,
  delivering_at            DATETIME(6)  NULL,
  completed_at             DATETIME(6)  NULL,
  cancelled_at             DATETIME(6)  NULL,
  cancel_reason_code       VARCHAR(64)  NULL,
  cancel_reason_text       VARCHAR(500) NULL,
  cancelled_by_actor_type  VARCHAR(32)  NULL,         -- USER | SYSTEM | JOB
  cancelled_by_user_id     BINARY(16)   NULL,
  created_at               DATETIME(6)  NOT NULL,
  updated_at               DATETIME(6)  NOT NULL,
  version                  BIGINT       NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ord_order__order_code (order_code),
  UNIQUE KEY uk_ord_order__group_order_session_id (group_order_session_id),   -- 1 session → tối đa 1 Order
  KEY ix_ord_order__branch_status_requested (branch_id, status, requested_start_at),
  KEY ix_ord_order__branch_date_slot (branch_id, requested_date, slot_start_time),
  KEY ix_ord_order__customer_placed (customer_id, placed_at),
  CONSTRAINT ck_ord_order__amounts CHECK (
    gross_product_subtotal >= 0 AND product_discount_total >= 0 AND order_discount_total >= 0
    AND delivery_fee >= 0 AND delivery_discount_total >= 0 AND delivery_discount_total <= delivery_fee
    AND grand_total >= 0),
  CONSTRAINT ck_ord_order__grand_total CHECK (
    grand_total = gross_product_subtotal - product_discount_total - order_discount_total
                  + delivery_fee - delivery_discount_total)
);

-- Không có lifecycle riêng (§7.8). Snapshot đầy đủ để Report dùng (Report §15.5)
CREATE TABLE ord_order_item (
  id                              BINARY(16)   NOT NULL,
  order_id                        BINARY(16)   NOT NULL,
  line_no                         INT          NOT NULL,
  product_id                      BINARY(16)   NOT NULL,
  variant_id                      BINARY(16)   NOT NULL,
  product_name_snapshot           VARCHAR(160) NOT NULL,
  variant_name_snapshot           VARCHAR(128) NOT NULL,
  primary_category_id_snapshot    BINARY(16)   NULL,
  primary_category_name_snapshot  VARCHAR(128) NULL,
  quantity                        INT          NOT NULL,
  unit_base_price                 BIGINT       NOT NULL, -- giá Variant hiệu lực tại Branch
  unit_options_price              BIGINT       NOT NULL DEFAULT 0,
  unit_price                      BIGINT       NOT NULL, -- base + options
  gross_line_total                BIGINT       NOT NULL, -- unit_price × quantity
  product_discount_amount         BIGINT       NOT NULL DEFAULT 0,
  order_discount_allocated        BIGINT       NOT NULL DEFAULT 0,
  net_line_total                  BIGINT       NOT NULL,
  item_note                       VARCHAR(255) NULL,
  group_participant_customer_id   BINARY(16)   NULL,   -- Group Order §11.11
  participant_name_snapshot       VARCHAR(128) NULL,
  created_at                      DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ord_order_item__order_line (order_id, line_no),
  KEY ix_ord_order_item__product_id (product_id),
  CONSTRAINT fk_ord_order_item__order_id FOREIGN KEY (order_id) REFERENCES ord_order (id),
  CONSTRAINT ck_ord_order_item__qty CHECK (quantity > 0),
  CONSTRAINT ck_ord_order_item__amounts CHECK (
    unit_price = unit_base_price + unit_options_price
    AND gross_line_total = unit_price * quantity
    AND net_line_total = gross_line_total - product_discount_amount - order_discount_allocated
    AND net_line_total >= 0)
);

CREATE TABLE ord_order_item_option (
  id                         BINARY(16)   NOT NULL,
  order_item_id              BINARY(16)   NOT NULL,
  option_group_id            BINARY(16)   NOT NULL,
  option_group_name_snapshot VARCHAR(128) NOT NULL,
  option_item_id             BINARY(16)   NOT NULL,
  option_item_name_snapshot  VARCHAR(128) NOT NULL,
  extra_price                BIGINT       NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ord_order_item_option__item_option (order_item_id, option_item_id),
  CONSTRAINT fk_ord_order_item_option__order_item_id FOREIGN KEY (order_item_id) REFERENCES ord_order_item (id),
  CONSTRAINT ck_ord_order_item_option__price CHECK (extra_price >= 0)
);

CREATE TABLE ord_order_status_history (
  id            BINARY(16)   NOT NULL,
  order_id      BINARY(16)   NOT NULL,
  from_status   VARCHAR(32)  NULL,
  to_status     VARCHAR(32)  NOT NULL,
  command       VARCHAR(64)  NOT NULL,                -- CreateOrder | ConfirmOrder | StartPreparing | MarkReady | CompleteOrder | CancelOrder
  actor_type    VARCHAR(32)  NOT NULL,                -- USER | SYSTEM | JOB
  actor_user_id BINARY(16)   NULL,
  actor_persona VARCHAR(32)  NULL,
  reason        VARCHAR(500) NULL,
  is_privileged TINYINT(1)   NOT NULL DEFAULT 0,      -- ví dụ cancel sau PREPARING, override READY
  occurred_at   DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  KEY ix_ord_order_status_history__order_occurred (order_id, occurred_at),
  CONSTRAINT fk_ord_order_status_history__order_id FOREIGN KEY (order_id) REFERENCES ord_order (id)
);

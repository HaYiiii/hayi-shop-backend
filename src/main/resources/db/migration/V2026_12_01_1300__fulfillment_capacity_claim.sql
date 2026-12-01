-- One Order's claim on a slot counter (ERD 08-fulfillment, Fulfillment §8.5). Written by Create Order (S5),
-- released by cancellation. DDL copied from canonical docs/architecture/erd/08-fulfillment.md.

CREATE TABLE ful_capacity_claim (
  id               BINARY(16)  NOT NULL,
  slot_capacity_id BINARY(16)  NOT NULL,
  order_id         BINARY(16)  NOT NULL,              -- → ord_order
  orders_count     INT         NOT NULL DEFAULT 1,
  items_count      INT         NOT NULL,
  status           VARCHAR(32) NOT NULL,              -- ACTIVE | RELEASED
  claimed_at       DATETIME(6) NOT NULL,
  released_at      DATETIME(6) NULL,
  release_reason   VARCHAR(64) NULL,                  -- CANCELLED | AMENDED_REALLOCATED
  active_order_marker BINARY(16) AS (CASE WHEN status = 'ACTIVE' THEN order_id END) STORED,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ful_capacity_claim__active_order (active_order_marker),
  KEY ix_ful_capacity_claim__order_id (order_id),
  CONSTRAINT fk_ful_capacity_claim__slot_capacity_id FOREIGN KEY (slot_capacity_id) REFERENCES ful_slot_capacity (id),
  CONSTRAINT ck_ful_capacity_claim__counts CHECK (orders_count >= 0 AND items_count >= 0)
);

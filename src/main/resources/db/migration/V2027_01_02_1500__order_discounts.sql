-- Order discount snapshot (ERD 07-order, Promotion §10.9, BE #262): one row per Promotion applied, with the rule as it
-- was applied and its split over the items. DDL copied from canonical docs/architecture/erd/07-order.md.

CREATE TABLE ord_order_discount (
  id                     BINARY(16)   NOT NULL,
  order_id               BINARY(16)   NOT NULL,
  promotion_id           BINARY(16)   NOT NULL,
  coupon_code_id         BINARY(16)   NULL,
  promotion_name_snapshot VARCHAR(160) NOT NULL,
  discount_scope         VARCHAR(32)  NOT NULL,
  benefit_type           VARCHAR(32)  NOT NULL,
  amount                 BIGINT       NOT NULL,
  promotion_snapshot     JSON         NOT NULL,
  PRIMARY KEY (id),
  KEY ix_ord_order_discount__order_id (order_id),
  KEY ix_ord_order_discount__promotion_id (promotion_id),
  CONSTRAINT fk_ord_order_discount__order_id FOREIGN KEY (order_id) REFERENCES ord_order (id),
  CONSTRAINT ck_ord_order_discount__amount CHECK (amount >= 0)
);

CREATE TABLE ord_order_discount_allocation (
  order_discount_id BINARY(16) NOT NULL,
  order_item_id     BINARY(16) NOT NULL,
  amount            BIGINT     NOT NULL,
  PRIMARY KEY (order_discount_id, order_item_id),
  CONSTRAINT fk_ord_order_discount_allocation__discount_id FOREIGN KEY (order_discount_id) REFERENCES ord_order_discount (id),
  CONSTRAINT fk_ord_order_discount_allocation__item_id FOREIGN KEY (order_item_id) REFERENCES ord_order_item (id),
  CONSTRAINT ck_ord_order_discount_allocation__amount CHECK (amount >= 0)
);

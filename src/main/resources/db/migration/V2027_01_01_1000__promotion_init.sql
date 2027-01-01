-- Promotion module tables (ERD 10-promotion, Promotion §10.1–10.12), BE #258.
-- DDL copied from canonical docs/architecture/erd/10-promotion.md.

CREATE TABLE prm_promotion (
  id                      BINARY(16)   NOT NULL,
  code                    VARCHAR(64)  NOT NULL,      -- mã nội bộ
  name                    VARCHAR(160) NOT NULL,
  description             VARCHAR(1000) NULL,
  activation_type         VARCHAR(32)  NOT NULL,      -- AUTOMATIC | COUPON
  status                  VARCHAR(32)  NOT NULL,      -- DRAFT | SCHEDULED | ACTIVE | PAUSED | EXPIRED | ARCHIVED
  priority                INT          NOT NULL DEFAULT 0,
  starts_at               DATETIME(6)  NULL,
  ends_at                 DATETIME(6)  NULL,

  benefit_type            VARCHAR(32)  NOT NULL,      -- PERCENTAGE | FIXED_AMOUNT | FREE_DELIVERY | FIXED_DELIVERY_DISCOUNT
  benefit_value           BIGINT       NOT NULL,      -- PERCENTAGE: basis point (1000 = 10%); còn lại VND
  max_discount_amount     BIGINT       NULL,
  scope_type              VARCHAR(32)  NOT NULL,      -- ORDER | PRODUCT | VARIANT | CATEGORY | COLLECTION | DELIVERY_FEE

  stacking_mode           VARCHAR(32)  NOT NULL,      -- EXCLUSIVE | STACKABLE | STACKABLE_WITH_SELECTED_GROUPS
  stacking_group          VARCHAR(32)  NOT NULL,      -- PRODUCT_DISCOUNT | ORDER_DISCOUNT | DELIVERY_DISCOUNT | LOYALTY_REWARD
  compatible_groups       JSON         NULL,          -- cho STACKABLE_WITH_SELECTED_GROUPS

  min_eligible_subtotal   BIGINT       NULL,          -- eligible Gross Product Subtotal trước discount, không gồm delivery
  first_order_only        TINYINT(1)   NOT NULL DEFAULT 0,
  eligibility             JSON         NULL,          -- weekdays, time windows, fulfillmentTypes, orderTypes (GROUP), slots

  total_limit             INT          NULL,
  per_customer_limit      INT          NULL,
  daily_limit             INT          NULL,
  per_branch_limit        INT          NULL,
  cancellation_usage_policy VARCHAR(32) NOT NULL DEFAULT 'RESTORE_USAGE', -- RESTORE_USAGE | KEEP_USAGE
  risk_policy             VARCHAR(32)  NULL,          -- NONE | REQUIRE_VERIFICATION | REVIEW_REQUIRED

  created_at              DATETIME(6)  NOT NULL,
  updated_at              DATETIME(6)  NOT NULL,
  version                 BIGINT       NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_prm_promotion__code (code),
  KEY ix_prm_promotion__status_window (status, starts_at, ends_at),
  CONSTRAINT ck_prm_promotion__benefit CHECK (benefit_value >= 0 AND (max_discount_amount IS NULL OR max_discount_amount >= 0)),
  CONSTRAINT ck_prm_promotion__window CHECK (ends_at IS NULL OR starts_at IS NULL OR ends_at > starts_at)
);

-- Coupon: nhiều code / promotion; personal voucher do Loyalty phát
CREATE TABLE prm_coupon_code (
  id                    BINARY(16)  NOT NULL,
  promotion_id          BINARY(16)  NOT NULL,
  code                  VARCHAR(64) NOT NULL,         -- normalized UPPER
  status                VARCHAR(32) NOT NULL,         -- ACTIVE | DISABLED | EXHAUSTED
  assigned_customer_id  BINARY(16)  NULL,             -- personal voucher
  max_redemptions       INT         NULL,             -- NULL = theo limit của promotion
  redeemed_count        INT         NOT NULL DEFAULT 0,
  valid_until           DATETIME(6) NULL,
  created_at            DATETIME(6) NOT NULL,
  updated_at            DATETIME(6) NOT NULL,
  version               BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_prm_coupon_code__code (code),
  KEY ix_prm_coupon_code__promotion_id (promotion_id),
  KEY ix_prm_coupon_code__assigned_customer (assigned_customer_id),
  CONSTRAINT fk_prm_coupon_code__promotion_id FOREIGN KEY (promotion_id) REFERENCES prm_promotion (id),
  CONSTRAINT ck_prm_coupon_code__count CHECK (redeemed_count >= 0 AND (max_redemptions IS NULL OR redeemed_count <= max_redemptions))
);

CREATE TABLE prm_promotion_target (
  promotion_id BINARY(16)  NOT NULL,
  target_type  VARCHAR(32) NOT NULL,                  -- PRODUCT | VARIANT | CATEGORY | COLLECTION
  target_id    BINARY(16)  NOT NULL,                  -- → cat_*
  is_excluded  TINYINT(1)  NOT NULL DEFAULT 0,
  PRIMARY KEY (promotion_id, target_type, target_id),
  KEY ix_prm_promotion_target__target (target_type, target_id),
  CONSTRAINT fk_prm_promotion_target__promotion_id FOREIGN KEY (promotion_id) REFERENCES prm_promotion (id)
);

-- Không có dòng nào = mọi Branch
CREATE TABLE prm_promotion_branch (
  promotion_id BINARY(16) NOT NULL,
  branch_id    BINARY(16) NOT NULL,
  PRIMARY KEY (promotion_id, branch_id),
  KEY ix_prm_promotion_branch__branch_id (branch_id),
  CONSTRAINT fk_prm_promotion_branch__promotion_id FOREIGN KEY (promotion_id) REFERENCES prm_promotion (id)
);

-- Hard-limit counter: atomic conditional UPDATE khi Create Order
CREATE TABLE prm_usage_counter (
  id            BINARY(16)  NOT NULL,
  promotion_id  BINARY(16)  NOT NULL,
  counter_scope VARCHAR(32) NOT NULL,                 -- TOTAL | DAILY | BRANCH | CUSTOMER
  scope_key     VARCHAR(64) NOT NULL,                 -- '*' | 'yyyy-MM-dd' | branchId hex | customerId hex
  used_count    INT         NOT NULL DEFAULT 0,
  updated_at    DATETIME(6) NOT NULL,
  version       BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_prm_usage_counter__scope (promotion_id, counter_scope, scope_key),
  CONSTRAINT fk_prm_usage_counter__promotion_id FOREIGN KEY (promotion_id) REFERENCES prm_promotion (id),
  CONSTRAINT ck_prm_usage_counter__used CHECK (used_count >= 0)
);

-- consume/restore log; idempotent theo (promotion, order, action)
CREATE TABLE prm_promotion_usage (
  id              BINARY(16)  NOT NULL,
  promotion_id    BINARY(16)  NOT NULL,
  coupon_code_id  BINARY(16)  NULL,
  order_id        BINARY(16)  NOT NULL,               -- → ord_order
  customer_id     BINARY(16)  NOT NULL,               -- GROUP: Host
  branch_id       BINARY(16)  NOT NULL,
  usage_action    VARCHAR(32) NOT NULL,               -- CONSUME | RESTORE
  discount_amount BIGINT      NOT NULL,
  occurred_at     DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_prm_promotion_usage__promotion_order_action (promotion_id, order_id, usage_action),
  KEY ix_prm_promotion_usage__customer (customer_id, promotion_id),
  KEY ix_prm_promotion_usage__order_id (order_id),
  CONSTRAINT fk_prm_promotion_usage__promotion_id FOREIGN KEY (promotion_id) REFERENCES prm_promotion (id),
  CONSTRAINT fk_prm_promotion_usage__coupon_code_id FOREIGN KEY (coupon_code_id) REFERENCES prm_coupon_code (id)
);

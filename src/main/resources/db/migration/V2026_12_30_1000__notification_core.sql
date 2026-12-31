-- Notification core (Notification §14.3, §14.7–14.9, ERD 14, BE #226). Settings / preference tables come with N3.

-- per recipient; user state tách delivery state (§14.7)
CREATE TABLE ntf_notification (
  id                 BINARY(16)    NOT NULL,
  notification_type  VARCHAR(64)   NOT NULL,          -- ORDER_READY | PAYMENT_EXPIRING | SOLD_OUT_DIGEST | ...
  priority_class     VARCHAR(32)   NOT NULL,          -- SECURITY_CRITICAL | FINANCIAL_CRITICAL | ACTIVE_ORDER_CRITICAL | STANDARD | MARKETING
  recipient_user_id  BINARY(16)    NOT NULL,          -- → iam_user
  recipient_persona  VARCHAR(32)   NOT NULL,          -- CUSTOMER | STAFF
  branch_id          BINARY(16)    NULL,
  source_type        VARCHAR(32)   NULL,              -- ORDER | PAYMENT | GROUP_ORDER | CATALOG | ...
  source_id          BINARY(16)    NULL,
  dedup_key          VARCHAR(191)  NOT NULL,          -- type + source + recipient (+ state)
  template_id        BINARY(16)    NULL,
  locale             VARCHAR(16)   NOT NULL DEFAULT 'vi-VN',
  title_rendered     VARCHAR(255)  NOT NULL,          -- lưu bản đã render để vẫn hiểu được sau khi template đổi
  body_rendered      VARCHAR(2000) NOT NULL,
  deep_link          VARCHAR(500)  NULL,            -- không grant authorization
  payload            JSON          NULL,
  user_state         VARCHAR(32)   NOT NULL DEFAULT 'UNREAD', -- UNREAD | READ | ARCHIVED
  read_at            DATETIME(6)   NULL,
  scheduled_for      DATETIME(6)   NULL,              -- quiet hours: dời gửi non-critical
  expires_at         DATETIME(6)   NULL,              -- suppress stale
  created_at         DATETIME(6)   NOT NULL,
  updated_at         DATETIME(6)   NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ntf_notification__dedup_key (dedup_key),
  KEY ix_ntf_notification__recipient_state (recipient_user_id, recipient_persona, user_state, created_at),
  KEY ix_ntf_notification__source (source_type, source_id)
);

CREATE TABLE ntf_notification_delivery (
  id                  BINARY(16)   NOT NULL,
  notification_id     BINARY(16)   NOT NULL,
  channel             VARCHAR(32)  NOT NULL,          -- IN_APP | EMAIL | SMS | ZALO | PUSH
  status              VARCHAR(32)  NOT NULL,          -- PENDING | PROCESSING | SENT | DELIVERED | FAILED | CANCELLED
  attempt_count       INT          NOT NULL DEFAULT 0,
  next_attempt_at     DATETIME(6)  NULL,
  last_error          VARCHAR(500) NULL,
  provider_message_id VARCHAR(128) NULL,
  is_fallback         TINYINT(1)   NOT NULL DEFAULT 0,
  sent_at             DATETIME(6)  NULL,
  delivered_at        DATETIME(6)  NULL,
  created_at          DATETIME(6)  NOT NULL,
  updated_at          DATETIME(6)  NOT NULL,
  version             BIGINT       NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ntf_notification_delivery__notification_channel (notification_id, channel),
  KEY ix_ntf_notification_delivery__status_next (status, next_attempt_at),
  CONSTRAINT fk_ntf_notification_delivery__notification_id FOREIGN KEY (notification_id) REFERENCES ntf_notification (id)
);

-- key: notificationType + channel + locale; versioned; không executable expression
CREATE TABLE ntf_notification_template (
  id                BINARY(16)    NOT NULL,
  notification_type VARCHAR(64)   NOT NULL,
  channel           VARCHAR(32)   NOT NULL,
  locale            VARCHAR(16)   NOT NULL,
  version_no        INT           NOT NULL,
  subject_template  VARCHAR(255)  NULL,
  body_template     TEXT          NOT NULL,           -- placeholder an toàn (Mustache-like, logic-less)
  status            VARCHAR(32)   NOT NULL,           -- DRAFT | ACTIVE | RETIRED
  created_at        DATETIME(6)   NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ntf_notification_template__key_version (notification_type, channel, locale, version_no)
);

-- Decision BM1: template seed sẵn, quản lý template để sau MVP
INSERT INTO ntf_notification_template
  (id, notification_type, channel, locale, version_no, subject_template, body_template, status, created_at)
VALUES
  (UNHEX('019B6E2A00007A2E8D4C000000000001'), 'ORDER_READY', 'IN_APP', 'vi-VN', 1,
   'Đơn {{orderCode}} đã sẵn sàng', 'Mời bạn đến quầy nhận đồ tại {{branchName}}.', 'ACTIVE', UTC_TIMESTAMP(6));

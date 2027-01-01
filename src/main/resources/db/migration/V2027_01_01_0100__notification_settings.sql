-- BE #228: per-user notification settings and preferences (ERD 14, API 15 §2). `version` backs ETag / If-Match
-- "v{n}" (API README §8), a technical addition to ERD 14; no row = the defaults at version 0.
CREATE TABLE ntf_user_notification_setting (
  user_id           BINARY(16)  NOT NULL,
  locale            VARCHAR(16) NOT NULL DEFAULT 'vi-VN',
  quiet_hours_start TIME        NULL,
  quiet_hours_end   TIME        NULL,                 -- có thể qua nửa đêm
  updated_at        DATETIME(6) NOT NULL,
  version           BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id)
);

-- Mandatory class (SECURITY/FINANCIAL/ACTIVE_ORDER critical) không thể tắt hoàn toàn (application)
CREATE TABLE ntf_notification_preference (
  user_id    BINARY(16)  NOT NULL,
  category   VARCHAR(64) NOT NULL,                    -- ORDER_UPDATES | PROMOTION | LOYALTY | DIGEST | ...
  channel    VARCHAR(32) NOT NULL,
  is_enabled TINYINT(1)  NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY (user_id, category, channel)
);

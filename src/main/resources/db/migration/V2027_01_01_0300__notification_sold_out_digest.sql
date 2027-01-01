-- BE #230: the sold-out digest (Notification §14.10, Decision BQ4), ERD 14.
-- One row per Branch + local date + slot ('09:00' | '21:00'): it makes the digest happen once, and keeps the set of
-- stopped items, so the next digest counts what reopened since. Written after the notices of that digest.
CREATE TABLE ntf_sold_out_digest (
  id               BINARY(16)  NOT NULL,
  branch_id        BINARY(16)  NOT NULL,   -- → brn_branch (no FK across modules)
  digest_date      DATE        NOT NULL,   -- Branch local date
  digest_slot      CHAR(5)     NOT NULL,   -- 09:00 | 21:00
  stopped_targets  JSON        NOT NULL,   -- ["PRODUCT:<id>", "VARIANT:<id>", "OPTION_ITEM:<id>", …]
  sold_out_count   INT         NOT NULL,
  reopened_count   INT         NOT NULL,
  created_at       DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ntf_sold_out_digest__branch_slot (branch_id, digest_date, digest_slot),
  KEY ix_ntf_sold_out_digest__branch_created (branch_id, created_at)
);

-- In-app template, copy as approved in mockup D3m (backoffice screen 50, BQ4). {{digestTime}} is the slot (HH:mm).
INSERT INTO ntf_notification_template
  (id, notification_type, channel, locale, version_no, subject_template, body_template, status, created_at)
VALUES
  (UNHEX('019B7A0000007A2E8D4C000000000006'), 'SOLD_OUT_DIGEST', 'IN_APP', 'vi-VN', 1,
   'Tóm tắt hết hàng {{digestTime}} · {{branchName}}',
   '{{soldOutCount}} món đang hết hoặc tạm ngưng, {{reopenedCount}} món đã mở lại từ lần trước.', 'ACTIVE',
   UTC_TIMESTAMP(6));

-- Shared idempotency (ERD 00-platform, API README §7, Decision AY).
CREATE TABLE plt_idempotency_record (
  id                  BINARY(16)   NOT NULL,
  scope               VARCHAR(64)  NOT NULL,          -- e.g. CREATE_ORDER, BRANCH_CLOSE
  actor_ref           BINARY(16)   NOT NULL,          -- userId (or system id)
  idem_key            VARCHAR(128) NOT NULL,
  request_fingerprint CHAR(64)     NOT NULL,          -- SHA-256 of the canonical request
  status              VARCHAR(32)  NOT NULL,          -- IN_PROGRESS | COMPLETED | FAILED
  result_type         VARCHAR(64)  NULL,
  result_id           BINARY(16)   NULL,
  response_snapshot   JSON         NULL,
  created_at          DATETIME(6)  NOT NULL,
  completed_at        DATETIME(6)  NULL,
  expires_at          DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_plt_idempotency_record__scope_actor_key (scope, actor_ref, idem_key),
  KEY ix_plt_idempotency_record__expires_at (expires_at)
);

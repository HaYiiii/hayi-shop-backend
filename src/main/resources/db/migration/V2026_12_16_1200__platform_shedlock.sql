-- Distributed lock of scheduled jobs (Outbox/Jobs §20.9, BE #156): ShedLock + MySQL, no Redis.
-- DDL copied from canonical docs/architecture/erd/16-foundation.md (ShedLock JdbcTemplateLockProvider schema).
CREATE TABLE shedlock (
  name       VARCHAR(64)  NOT NULL,
  lock_until TIMESTAMP(3) NOT NULL,
  locked_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  locked_by  VARCHAR(255) NOT NULL,
  PRIMARY KEY (name)
);

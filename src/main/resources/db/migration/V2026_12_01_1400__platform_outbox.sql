-- Project outbox (ERD 16-foundation, Decision E). S5 only writes events in the business transaction (OrderCreated);
-- the relay and the first consumer come in S6. DDL copied from canonical docs/architecture/erd/16-foundation.md.

-- Ghi CÙNG transaction với business state. Outbox ≠ Event Store ≠ Broker.
CREATE TABLE evt_outbox_event (
  id             BINARY(16)   NOT NULL,               -- = eventId (consumer dedup)
  event_type     VARCHAR(128) NOT NULL,               -- OrderCreated, RefundCompleted, ...
  source_module  VARCHAR(32)  NOT NULL,
  aggregate_type VARCHAR(64)  NULL,
  aggregate_id   BINARY(16)   NULL,
  payload        JSON         NOT NULL,               -- explicit, không dump entity graph
  status         VARCHAR(32)  NOT NULL,               -- PENDING | DISPATCHED | DEAD_LETTER (tổng hợp từ delivery)
  occurred_at    DATETIME(6)  NOT NULL,
  dispatched_at  DATETIME(6)  NULL,
  trace_id       VARCHAR(64)  NULL,
  correlation_id VARCHAR(64)  NULL,
  PRIMARY KEY (id),
  KEY ix_evt_outbox_event__status_occurred (status, occurred_at),
  KEY ix_evt_outbox_event__aggregate (aggregate_type, aggregate_id, occurred_at)
);

-- 1 dòng / (event, handler): retry/backoff/dead-letter độc lập từng consumer
CREATE TABLE evt_outbox_delivery (
  event_id        BINARY(16)   NOT NULL,
  handler_name    VARCHAR(128) NOT NULL,              -- ví dụ loyalty.EarnOnOrderCompleted
  status          VARCHAR(32)  NOT NULL,              -- PENDING | PROCESSING | PROCESSED | FAILED | DEAD_LETTER
  attempt_count   INT          NOT NULL DEFAULT 0,
  next_attempt_at DATETIME(6)  NOT NULL,
  claimed_by      VARCHAR(128) NULL,                  -- instance id
  claimed_until   DATETIME(6)  NULL,                  -- lease; quá hạn ⇒ worker khác claim lại
  last_error      VARCHAR(1000) NULL,
  processed_at    DATETIME(6)  NULL,
  updated_at      DATETIME(6)  NOT NULL,
  PRIMARY KEY (event_id, handler_name),
  KEY ix_evt_outbox_delivery__claimable (status, next_attempt_at),
  CONSTRAINT fk_evt_outbox_delivery__event_id FOREIGN KEY (event_id) REFERENCES evt_outbox_event (id)
);

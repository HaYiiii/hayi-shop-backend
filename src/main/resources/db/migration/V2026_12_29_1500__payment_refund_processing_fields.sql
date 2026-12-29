-- Staff see when paying back started and why it failed after a reload (ERD 09 `pay_refund`, BK7, BE #203)
ALTER TABLE pay_refund
  ADD COLUMN processing_started_at DATETIME(6) NULL AFTER approved_at,
  ADD COLUMN fail_reason VARCHAR(500) NULL AFTER processing_started_at;

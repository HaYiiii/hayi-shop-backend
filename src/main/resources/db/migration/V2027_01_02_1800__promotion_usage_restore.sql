-- Manual restore of Promotion usage (ERD 10, API 11 §1, BE #263): who restored it and why; both NULL when the
-- Order's cancellation restored it. Plus the index the usage log pages by, newest first.
-- DDL copied from canonical docs/architecture/erd/10-promotion.md.

ALTER TABLE prm_promotion_usage
  ADD COLUMN restored_by_user_id BINARY(16)   NULL AFTER occurred_at,
  ADD COLUMN restore_reason      VARCHAR(500) NULL AFTER restored_by_user_id,
  ADD KEY ix_prm_promotion_usage__promotion_time (promotion_id, occurred_at, id),
  ADD CONSTRAINT ck_prm_promotion_usage__restore CHECK (usage_action = 'RESTORE'
    OR (restored_by_user_id IS NULL AND restore_reason IS NULL));

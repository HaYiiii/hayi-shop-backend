-- BE #175 (ERD 09): the Payment Review queue reads candidate Payments through indexes instead of every Payment of
-- the Branch. review_open holds exactly when a label that depends on the Payment row alone can apply (Decision BH1,
-- ReviewLabel): PARTIALLY_PAID, REVIEW_REQUIRED, OVERPAYMENT, and the deposit still missing that PAYMENT_EXPIRING and
-- UNDERPAYMENT need. PENDING_VERIFICATION and STAFF_HOLD come from a reported transaction or an active hold, found
-- through their own keys (PaymentReviewService.CANDIDATE_SOURCES). A new row label must be added here too.
-- CANCELLED and REFUNDED are out of the queue (BH1) and out of review_open, so their history is not read.
ALTER TABLE pay_payment
  ADD COLUMN review_open TINYINT(1) AS (settlement_status NOT IN ('CANCELLED', 'REFUNDED') AND (
    settlement_status = 'PARTIALLY_PAID'
    OR workflow_state = 'REVIEW_REQUIRED'
    OR verified_net_paid_amount > payable_amount
    OR verified_net_paid_amount < required_prepayment_amount)) STORED,
  ADD KEY ix_pay_payment__branch_review_open (branch_id, review_open, payment_due_at);

ALTER TABLE pay_payment_hold
  ADD KEY ix_pay_payment_hold__active (released_at, held_until);

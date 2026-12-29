-- BE #188 (ERD 09): the refund labels of the Payment Review queue (REFUND_REQUESTED, REFUND_APPROVAL_REQUIRED,
-- REFUND_PROCESSING, Decision BK3) find their Payments through the open Refunds (REQUESTED / APPROVED / PROCESSING,
-- BK10), one more source of PaymentReviewService.CANDIDATE_SOURCES. The key starts with the status so the queue does
-- not read the completed, failed or cancelled history.
ALTER TABLE pay_refund
  ADD KEY ix_pay_refund__open (status, payment_id);

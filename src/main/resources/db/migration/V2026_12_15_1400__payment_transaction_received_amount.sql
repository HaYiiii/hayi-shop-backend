-- What actually arrived when Staff verify or collect (BE #162, Decision BI2, ERD 09-payment): `amount` keeps what was
-- asked, so a short or extra transfer stays visible and paid_amount = Σ received_amount of SUCCEEDED transactions.
ALTER TABLE pay_payment_transaction
  ADD COLUMN received_amount BIGINT NULL AFTER amount,
  ADD CONSTRAINT ck_pay_payment_transaction__received CHECK (received_amount IS NULL OR received_amount > 0);

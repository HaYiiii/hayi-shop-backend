-- What actually arrived when Staff verify or collect (BE #162, Decision BI, ERD 09-payment): `amount` keeps what was
-- asked, so a short or extra transfer stays visible and paid_amount = Σ received_amount of SUCCEEDED transactions.
ALTER TABLE pay_payment_transaction
  ADD COLUMN received_amount BIGINT NULL AFTER amount;

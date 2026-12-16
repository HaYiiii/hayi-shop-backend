-- Staff hold có thời hạn / reason / audit (Payment §9.8, ERD 09, BE #165)
CREATE TABLE pay_payment_hold (
  id                BINARY(16)   NOT NULL,
  payment_id        BINARY(16)   NOT NULL,
  reason            VARCHAR(500) NOT NULL,
  held_by_user_id   BINARY(16)   NOT NULL,
  held_until        DATETIME(6)  NOT NULL,
  released_at       DATETIME(6)  NULL,
  released_by_user_id BINARY(16) NULL,
  created_at        DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  KEY ix_pay_payment_hold__payment_id (payment_id),
  CONSTRAINT fk_pay_payment_hold__payment_id FOREIGN KEY (payment_id) REFERENCES pay_payment (id)
);

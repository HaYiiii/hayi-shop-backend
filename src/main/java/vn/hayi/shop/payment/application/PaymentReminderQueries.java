package vn.hayi.shop.payment.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import vn.hayi.shop.payment.api.PaymentReminders;
import vn.hayi.shop.platform.persistence.UuidBinary;

/** {@link PaymentReminders} on the transaction table's {@code (status, expires_at)} index. */
@Service
class PaymentReminderQueries implements PaymentReminders {

	private final JdbcClient jdbc;

	PaymentReminderQueries(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public List<ExpiringQr> qrExpiring(Instant after, Instant until) {
		return this.jdbc.sql("""
				SELECT t.id, t.payment_id, p.order_id, p.branch_id, p.payer_customer_id, t.amount, t.expires_at
				FROM pay_payment_transaction t JOIN pay_payment p ON p.id = t.payment_id
				WHERE t.status = 'CREATED' AND t.method = 'MANUAL_QR_TRANSFER'
				  AND t.expires_at > ? AND t.expires_at <= ?
				  AND p.settlement_status IN ('UNPAID', 'PARTIALLY_PAID')
				  AND NOT EXISTS (SELECT 1 FROM pay_payment_transaction r
				                  WHERE r.payment_id = t.payment_id AND r.status = 'CUSTOMER_REPORTED')
				ORDER BY t.expires_at
				""").params(utc(after), utc(until))
			.query((rs, n) -> new ExpiringQr(UuidBinary.fromBytes(rs.getBytes(1)), UuidBinary.fromBytes(rs.getBytes(2)),
					UuidBinary.fromBytes(rs.getBytes(3)), UuidBinary.fromBytes(rs.getBytes(4)),
					UuidBinary.fromBytes(rs.getBytes(5)), rs.getLong(6), instant(rs, 7)))
			.list();
	}

	@Override
	public List<WaitingTransfer> reportedWaiting(Instant from, Instant until) {
		return this.jdbc.sql("""
				SELECT t.id, t.payment_id, p.order_id, p.branch_id, t.amount, t.customer_reported_at
				FROM pay_payment_transaction t JOIN pay_payment p ON p.id = t.payment_id
				WHERE t.status = 'CUSTOMER_REPORTED' AND t.customer_reported_at >= ? AND t.customer_reported_at <= ?
				  AND (p.settlement_status <> 'REFUNDED' OR p.cancelled_at IS NOT NULL)
				ORDER BY t.customer_reported_at
				""").params(utc(from), utc(until))
			.query((rs, n) -> new WaitingTransfer(UuidBinary.fromBytes(rs.getBytes(1)),
					UuidBinary.fromBytes(rs.getBytes(2)), UuidBinary.fromBytes(rs.getBytes(3)),
					UuidBinary.fromBytes(rs.getBytes(4)), rs.getLong(5), instant(rs, 6)))
			.list();
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	private static Instant instant(ResultSet rs, int column) throws SQLException {
		return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
	}

}

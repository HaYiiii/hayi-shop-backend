package vn.hayi.shop.payment.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentCashFlows;
import vn.hayi.shop.platform.persistence.UuidBinary;

@Component
class PaymentCashFlowQueries implements PaymentCashFlows {

	private final JdbcClient jdbc;

	PaymentCashFlowQueries(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Both sums are read in one transaction, so they describe the same moment. */
	@Override
	@Transactional(readOnly = true)
	public CashFlow between(Instant fromInclusive, Instant toExclusive, UUID branchId) {
		Map<String, Object> params = new HashMap<>();
		params.put("from", Timestamp.from(fromInclusive));
		params.put("to", Timestamp.from(toExclusive));
		String branch = "";
		if (branchId != null) {
			params.put("branchId", UuidBinary.toBytes(branchId));
			branch = " AND p.branch_id = :branchId";
		}
		long collected = sum("""
				SELECT COALESCE(SUM(COALESCE(t.received_amount, t.amount)), 0)
				FROM pay_payment_transaction t JOIN pay_payment p ON p.id = t.payment_id
				WHERE t.status = 'SUCCEEDED' AND t.verified_at >= :from AND t.verified_at < :to""" + branch, params);
		long refunded = sum("""
				SELECT COALESCE(SUM(r.amount), 0)
				FROM pay_refund r JOIN pay_payment p ON p.id = r.payment_id
				WHERE r.status = 'COMPLETED' AND r.completed_at >= :from AND r.completed_at < :to""" + branch, params);
		return new CashFlow(collected, refunded);
	}

	private long sum(String sql, Map<String, Object> params) {
		return this.jdbc.sql(sql).params(params).query(Long.class).single();
	}

}

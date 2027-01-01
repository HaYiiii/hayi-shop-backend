package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.UUID;

/** Money that actually moved in a period (Report §15.2 and §15.4). The caller has checked the permission. */
public interface PaymentCashFlows {

	/**
	 * @param fromInclusive start of the period
	 * @param toExclusive end of the period
	 * @param branchId {@code null} → every Branch
	 */
	CashFlow between(Instant fromInclusive, Instant toExclusive, UUID branchId);

	/**
	 * @param collected what arrived in confirmed payments, by the time it was confirmed
	 * @param refunded completed Refunds, by the time they completed (never the Order's date)
	 */
	record CashFlow(long collected, long refunded) {
	}

}

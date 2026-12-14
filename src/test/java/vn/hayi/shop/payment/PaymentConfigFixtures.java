package vn.hayi.shop.payment;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Saves a Branch's payment method config straight in the table, for other modules' checkout and order tests; the
 * Backoffice endpoint itself is tested in {@link BackofficePaymentMethodConfigTest}.
 */
public final class PaymentConfigFixtures {

	private PaymentConfigFixtures() {
	}

	/** {@code MANUAL_QR_TRANSFER} on, with a receiver and 15 / 60 / 30 minutes. */
	public static void offerQr(JdbcClient jdbc, UUID branchId, String requirement, String depositType,
			Long depositValue) {
		save(jdbc, branchId, "MANUAL_QR_TRANSFER", true, requirement, depositType, depositValue);
	}

	/** {@code PAY_AT_STORE} off: with QR still at its default (off) the Branch offers nothing (Decision BC10). */
	public static void stopPayAtStore(JdbcClient jdbc, UUID branchId) {
		save(jdbc, branchId, "PAY_AT_STORE", false, "NOT_REQUIRED", null, null);
	}

	private static void save(JdbcClient jdbc, UUID branchId, String method, boolean enabled, String requirement,
			String depositType, Long depositValue) {
		boolean qr = "MANUAL_QR_TRANSFER".equals(method);
		jdbc.sql("DELETE FROM pay_payment_method_config WHERE branch_id = ? AND method = ?")
			.params(UuidBinary.toBytes(branchId), method)
			.update();
		jdbc.sql("""
				INSERT INTO pay_payment_method_config (id, branch_id, method, is_enabled, prepayment_requirement,
				  deposit_type, deposit_value, due_minutes, review_grace_minutes, transaction_ttl_minutes,
				  qr_receiver_info, created_at, updated_at, version)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 1)
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(branchId), method, enabled, requirement,
					depositType, depositValue, qr ? 15 : null, qr ? 60 : null, qr ? 30 : null,
					qr ? "{\"bankCode\": \"VCB\", \"accountNo\": \"0123456789\", \"accountName\": \"NGUYEN VAN A\"}"
							: null)
			.update();
	}

}

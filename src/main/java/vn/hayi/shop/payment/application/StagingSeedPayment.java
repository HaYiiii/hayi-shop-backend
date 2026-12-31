package vn.hayi.shop.payment.application;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.QrReceiverInfo;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.seed.StagingSeedContext;
import vn.hayi.shop.platform.seed.StagingSeedProperties;
import vn.hayi.shop.platform.seed.StagingSeedStep;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/**
 * Payment's part of the staging seed (BE #198, Decisions BC, BF5). {@code PAY_AT_STORE} is already offered by default
 * (nothing to prepay). {@code MANUAL_QR_TRANSFER} is turned on, full prepayment, with the receiver from the environment
 * (the bank code is checked against the VietQR list like any save); without a receiver it stays off and the log says
 * so. A method the Branch has already saved is left as it is.
 */
@Component
class StagingSeedPayment implements StagingSeedStep {

	private static final Logger LOG = LoggerFactory.getLogger(StagingSeedPayment.class);

	private final PaymentMethodConfigService configs;

	private final JdbcClient jdbc;

	StagingSeedPayment(PaymentMethodConfigService configs, JdbcClient jdbc) {
		this.configs = configs;
		this.jdbc = jdbc;
	}

	@Override
	public int order() {
		return 30;
	}

	@Override
	public void seed(StagingSeedContext context) {
		UUID branch = context.require(StagingSeedContext.BRANCH);
		if (saved(branch, "MANUAL_QR_TRANSFER")) {
			return;
		}
		StagingSeedProperties settings = context.properties();
		if (!settings.hasQrReceiver()) {
			LOG.warn("Staging seed: MANUAL_QR_TRANSFER left off; set HAYI_SEED_QR_BANK_CODE, HAYI_SEED_QR_ACCOUNT_NO "
					+ "and HAYI_SEED_QR_ACCOUNT_NAME");
			return;
		}
		ActorContext actor = ActorContext.staff(context.require(StagingSeedContext.OWNER_USER), null);
		this.configs.replace(branch, "MANUAL_QR_TRANSFER",
				new PaymentMethodConfigInput(null, true, "FULL_PREPAYMENT_REQUIRED", null, null, 15, 60, 30,
						new QrReceiverInfo(settings.qrBankCode().trim(), settings.qrAccountNo().trim(),
								settings.qrAccountName().trim())),
				new ExpectedVersion(0), actor, null, "staging-seed");
	}

	private boolean saved(UUID branch, String method) {
		return this.jdbc.sql("SELECT COUNT(*) FROM pay_payment_method_config"
				+ " WHERE branch_id = ? AND method = ? AND order_type IS NULL")
			.param(UuidBinary.toBytes(branch))
			.param(method)
			.query(Long.class)
			.single() > 0;
	}

}

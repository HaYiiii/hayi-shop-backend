package vn.hayi.shop.platform.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;

import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.application.OwnerBootstrapService;
import vn.hayi.shop.payment.api.PaymentMethodConfigs;

/**
 * The staging seed (BE #198) gives a fresh staging what the UAT flow needs, and a second run adds nothing: one ACTIVE
 * Branch with pickup slots, PAY_AT_STORE and MANUAL_QR_TRANSFER offered with the receiver from the environment, three
 * Products on sale there, and three staff.
 */
@SpringBootTest(properties = { "hayi.seed.staging.qr-bank-code=VCB", "hayi.seed.staging.qr-account-no=0123456789",
		"hayi.seed.staging.qr-account-name=HAYI UAT" })
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class })
class StagingSeedTest {

	@Autowired
	StagingSeedRunner runner;

	@Autowired
	OwnerBootstrapService bootstrap;

	@Autowired
	PaymentMethodConfigs payments;

	@Autowired
	JdbcClient jdbc;

	@Test
	void seedRunTwiceCreatesTheUatDataOnce() {
		this.bootstrap.bootstrap("owner.seed@hayi.test", "Seed-Owner-Temp-2026!");

		this.runner.seed();
		this.runner.seed();

		assertThat(count("SELECT COUNT(*) FROM brn_branch WHERE branch_code = 'UAT-HCM' AND status = 'ACTIVE'"))
			.isEqualTo(1);
		byte[] branch = this.jdbc.sql("SELECT id FROM brn_branch WHERE branch_code = 'UAT-HCM'")
			.query(byte[].class)
			.single();
		assertThat(count("SELECT COUNT(*) FROM brn_business_hour WHERE branch_id = ?", branch)).isEqualTo(7);
		assertThat(count("SELECT COUNT(*) FROM ful_branch_fulfillment_config WHERE branch_id = ?", branch))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM ful_weekly_schedule s JOIN ful_branch_fulfillment_config c"
				+ " ON c.id = s.config_id WHERE c.branch_id = ?", branch))
			.isEqualTo(7);
		assertThat(count("SELECT COUNT(*) FROM cat_category WHERE slug = 'uat-ca-phe'")).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM cat_product WHERE product_code LIKE 'UAT-%' AND status = 'ACTIVE'"))
			.isEqualTo(3);
		assertThat(count("SELECT COUNT(*) FROM cat_branch_product_listing WHERE branch_id = ?"
				+ " AND availability_state = 'AVAILABLE'", branch))
			.isEqualTo(3);
		assertThat(count("SELECT COUNT(*) FROM iam_login_identifier WHERE identifier_type = 'EMAIL'"
				+ " AND normalized_value IN ('uat.manager@uat.hayi.vn', 'uat.counter@uat.hayi.vn',"
				+ " 'uat.barista@uat.hayi.vn')"))
			.isEqualTo(3);
		assertThat(count("SELECT COUNT(*) FROM iam_user_branch_role WHERE branch_id = ?", branch)).isEqualTo(3);
		assertThat(count("SELECT COUNT(*) FROM pay_payment_method_config WHERE branch_id = ?", branch)).isEqualTo(1);
		assertThat(this.payments.effective(vn.hayi.shop.platform.persistence.UuidBinary.fromBytes(branch)))
			.filteredOn(PaymentMethodConfigs.EffectivePaymentMethod::enabled)
			.extracting(PaymentMethodConfigs.EffectivePaymentMethod::method)
			.containsExactlyInAnyOrder("PAY_AT_STORE", "MANUAL_QR_TRANSFER");
	}

	@Test
	void seedRefusedOnTheProdProfile() {
		StagingSeedRunner onProd = new StagingSeedRunner(new StagingSeedProperties(true, null, null, null, null),
				List.of(), new MockEnvironment().withProperty("spring.profiles.active", "prod"));

		assertThatIllegalStateException().isThrownBy(() -> onProd.run(new DefaultApplicationArguments()))
			.withMessageContaining("prod");
	}

	private long count(String sql, Object... params) {
		JdbcClient.StatementSpec statement = this.jdbc.sql(sql);
		for (Object param : params) {
			statement = statement.param(param);
		}
		return statement.query(Long.class).single();
	}

}

package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.payment.PaymentConfigFixtures;
import vn.hayi.shop.payment.application.PaymentMethodConfigService;

/**
 * Create Order reads the Branch's payment rules once (BE #169, Decision BE3–BE4): the Payment opens with the rule
 * quoted, and fingerprinted, in the same request, even when the Owner saves a new rule while the Order is placed.
 */
class CreateOrderPaymentRuleTest extends CustomerOrderTestSupport {

	@MockitoSpyBean
	PaymentMethodConfigService configs;

	@Test
	void thePaymentKeepsTheQuotedRuleWhenTheOwnerChangesItMidway() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "FIXED", 50_000L);
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);
		// Right after the first read in the request, the Owner raises the deposit and the payment due time.
		AtomicBoolean changed = new AtomicBoolean();
		doAnswer(call -> {
			Object rules = call.callRealMethod();
			if (changed.compareAndSet(false, true)) {
				this.jdbc.sql("UPDATE pay_payment_method_config SET deposit_value = 80000, due_minutes = 45"
						+ " WHERE branch_id = UUID_TO_BIN(?) AND method = 'MANUAL_QR_TRANSFER'")
					.params(this.branch.toString())
					.update();
			}
			return rules;
		}).when(this.configs).rulesInForce(any(UUID.class));
		clearInvocations(this.configs);

		MockHttpServletResponse created = create(this.customer,
				order(this.branch, preview, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.payment.requiredPrepaymentAmount"))
			.isEqualTo(50_000);
		assertThat(row("SELECT required_prepayment_amount,"
				+ " TIMESTAMPDIFF(MINUTE, created_at, payment_due_at) AS due_minutes"
				+ " FROM pay_payment WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("required_prepayment_amount", 50_000L).containsEntry("due_minutes", 15L);
		verify(this.configs, times(1)).rulesInForce(any(UUID.class));
	}

}

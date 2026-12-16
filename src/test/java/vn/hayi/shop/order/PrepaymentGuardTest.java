package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * Confirm and start-preparing need the prepayment (Decision C, Order §7.11–§7.12, Payment §9.12, BE #163). The QR
 * deposit and the verified money are set with SQL; verification itself is tested in {@link PaymentSettlementFlowTest}.
 */
class PrepaymentGuardTest extends CustomerOrderTestSupport {

	Session manager;

	@BeforeEach
	void setUpManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	@Test
	void payAtStoreIsConfirmedAndPreparedWithoutPrepayment() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		assertThat(command(orderId, "confirm").getStatus()).isEqualTo(200);
		assertThat(command(orderId, "start-preparing").getStatus()).isEqualTo(200);
	}

	@Test
	void aMissingDepositRefusesConfirmWithTheAmounts() throws Exception {
		String orderId = qrOrder(20_000);
		paid(orderId, 15_000);

		MockHttpServletResponse refused = command(orderId, "confirm");

		assertProblem(refused, 422, "PREPAYMENT_NOT_SATISFIED");
		String body = refused.getContentAsString();
		assertThat(JsonPath.<Integer>read(body, "$.requiredPrepaymentAmount")).isEqualTo(20_000);
		assertThat(JsonPath.<Integer>read(body, "$.verifiedNetPaidAmount")).isEqualTo(15_000);
		assertThat(JsonPath.<List<String>>read(body, "$.reasons")).containsExactly("PREPAYMENT_NOT_SATISFIED");
		assertThat(status(orderId)).isEqualTo("PENDING");
	}

	@Test
	void aReportedTransferIsNotEnoughToConfirm() throws Exception {
		String orderId = qrOrder(20_000);
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE order_id = UUID_TO_BIN(?)")
			.params(orderId)
			.update();

		MockHttpServletResponse refused = command(orderId, "confirm");

		assertProblem(refused, 422, "PREPAYMENT_NOT_SATISFIED");
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.reasons"))
			.containsExactly("PAYMENT_PENDING_VERIFICATION");
	}

	@Test
	void aMetDepositConfirms() throws Exception {
		String orderId = qrOrder(20_000);
		paid(orderId, 20_000);

		assertThat(command(orderId, "confirm").getStatus()).isEqualTo(200);
	}

	@Test
	void aRaisedDepositStopsPreparationUntilItIsPaid() throws Exception {
		String orderId = qrOrder(20_000);
		paid(orderId, 20_000);
		assertThat(command(orderId, "confirm").getStatus()).isEqualTo(200);
		// What an amendment after CONFIRMED does to the requirement (Order §7.12).
		this.jdbc.sql("UPDATE pay_payment SET required_prepayment_amount = 30000 WHERE order_id = UUID_TO_BIN(?)")
			.params(orderId)
			.update();

		assertProblem(command(orderId, "start-preparing"), 422, "PREPAYMENT_NOT_SATISFIED");
		paid(orderId, 30_000);
		assertThat(command(orderId, "start-preparing").getStatus()).isEqualTo(200);
	}

	@Test
	void bulkConfirmReportsThePrepaymentPerOrder() throws Exception {
		String atStore = placeOrder(this.customer, this.branch, 1);
		String unpaid = qrOrder(20_000);

		MockHttpServletResponse bulk = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/bulk/confirm")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"orderIds\": [\"" + atStore + "\", \"" + unpaid + "\"]}"));

		assertThat(bulk.getStatus()).as(bulk.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(bulk.getContentAsString(), "$.results[*].status"))
			.containsExactly("SUCCEEDED", "FAILED");
		assertThat(JsonPath.<String>read(bulk.getContentAsString(), "$.results[1].code"))
			.isEqualTo("PREPAYMENT_NOT_SATISFIED");
		assertThat(status(atStore)).isEqualTo("CONFIRMED");
		assertThat(status(unpaid)).isEqualTo("PENDING");
	}

	private String qrOrder(long required) throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = ?"
				+ " WHERE order_id = UUID_TO_BIN(?)")
			.params(required, orderId)
			.update();
		return orderId;
	}

	private void paid(String orderId, long amount) {
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = ?, settlement_status = 'PARTIALLY_PAID'"
				+ " WHERE order_id = UUID_TO_BIN(?)")
			.params(amount, orderId)
			.update();
	}

	private MockHttpServletResponse command(String orderId, String command) throws Exception {
		return perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
					.contentType(MediaType.APPLICATION_JSON)
					.content("{}"));
	}

	private String status(String orderId) {
		return this.jdbc.sql("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

}

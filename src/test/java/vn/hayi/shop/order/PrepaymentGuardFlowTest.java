package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.payment.PaymentConfigFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * The prepayment guard end to end (BE #189, Payment §9.12, Decision BI14): the Customer reports a QR transfer, Staff
 * verify it, Staff confirm the Order; a Refund completed before the confirm takes the deposit away again. The guard
 * reads the Payment under its row lock, after the Order lock, so money that leaves meanwhile is seen.
 */
class PrepaymentGuardFlowTest extends CustomerOrderTestSupport {

	@Autowired
	PlatformTransactionManager transactionManager;

	Session manager;

	Session managerSteppedUp;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpReportedTransfer() throws Exception {
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(managerId);
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		add(this.customer, this.branch, 1);
		String preview = preview(this.customer, this.branch);
		MockHttpServletResponse created = create(this.customer,
				order(this.branch, preview, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		this.orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		convertCart(this.orderId);
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();

		MockHttpServletResponse qr = perform(this.customer, post(customerPayment() + "/qr-transactions")
			.header("Idempotency-Key", UUID.randomUUID().toString()));
		assertThat(qr.getStatus()).as(qr.getContentAsString()).isEqualTo(201);
		String transactionId = JsonPath.read(qr.getContentAsString(), "$.transactionId");
		MockHttpServletResponse reported = perform(this.customer,
				post(customerPayment() + "/qr-transactions/" + transactionId + "/report-transferred"));
		assertThat(reported.getStatus()).as(reported.getContentAsString()).isEqualTo(200);
		assertProblem(confirm(), 422, "PREPAYMENT_NOT_SATISFIED");

		long amount = count("SELECT amount FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)", transactionId);
		MockHttpServletResponse verified = perform(this.manager,
				post(staffPayment() + "/transactions/" + transactionId + "/verify")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"receivedAmount\": %d, \"providerReference\": \"FT-E2E-%s\"}".formatted(amount,
							transactionId)));
		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Boolean>read(verified.getContentAsString(), "$.orderEligibleForConfirmation")).isTrue();
	}

	@Test
	void aReportedThenVerifiedTransferLetsStaffConfirm() throws Exception {
		MockHttpServletResponse confirmed = confirm();

		assertThat(confirmed.getStatus()).as(confirmed.getContentAsString()).isEqualTo(200);
		assertThat(orderStatus()).isEqualTo("CONFIRMED");
	}

	@Test
	void aRefundCompletedBeforeTheConfirmStopsIt() throws Exception {
		completeRefund(5_000);

		MockHttpServletResponse refused = confirm();

		assertProblem(refused, 422, "PREPAYMENT_NOT_SATISFIED");
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.reasons"))
			.containsExactly("PREPAYMENT_NOT_SATISFIED");
		assertThat(orderStatus()).isEqualTo("PENDING");
	}

	@Test
	void aRefundCompletingWhileTheConfirmWaitsForThePaymentIsRespected() throws Exception {
		// Another transaction holds the Payment row, as a Refund complete does, and takes 5 000 back.
		TransactionTemplate refunding = new TransactionTemplate(this.transactionManager);
		refunding.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<Void> refund = CompletableFuture.runAsync(() -> refunding.executeWithoutResult(tx -> {
			this.jdbc.sql("SELECT id FROM pay_payment WHERE id = UUID_TO_BIN(?) FOR UPDATE")
				.param(this.paymentId)
				.query(byte[].class)
				.single();
			this.jdbc.sql("UPDATE pay_payment SET refunded_amount = 5000, version = version + 1"
					+ " WHERE id = UUID_TO_BIN(?)").param(this.paymentId).update();
			locked.countDown();
			await(release);
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

		CompletableFuture<MockHttpServletResponse> confirming = CompletableFuture.supplyAsync(() -> {
			try {
				return confirm();
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		});
		Thread.sleep(500);
		assertThat(confirming).as("the guard waits for the Payment lock").isNotDone();
		release.countDown();
		refund.get(10, TimeUnit.SECONDS);

		assertProblem(confirming.get(30, TimeUnit.SECONDS), 422, "PREPAYMENT_NOT_SATISFIED");
		assertThat(orderStatus()).isEqualTo("PENDING");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	/** Request, approve (step-up), start and complete a cash Refund of {@code amount}. */
	private void completeRefund(long amount) throws Exception {
		MockHttpServletResponse requested = perform(this.manager, post(staffPayment() + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"CASH\", \"reasonCode\": \"STORE_ISSUE\"}".formatted(amount)));
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		String refund = staffPayment() + "/refunds/" + JsonPath.read(requested.getContentAsString(), "$.refundId");
		assertThat(perform(this.managerSteppedUp, post(refund + "/approve")).getStatus()).isEqualTo(200);
		assertThat(perform(this.manager, post(refund + "/start-processing")).getStatus()).isEqualTo(200);
		MockHttpServletResponse completed = perform(this.manager, post(refund + "/complete")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"evidenceObjectId\": \"%s\"}".formatted(refundEvidence())));
		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
	}

	private UUID refundEvidence() {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, 'REFUND_EVIDENCE', 'ACTIVE', 'PRIVATE', ?, ?, 0)
				""").params(UuidBinary.toBytes(id), "refund-evidence/" + id + ".pdf", now, now).update();
		return id;
	}

	private MockHttpServletResponse confirm() throws Exception {
		return perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + this.orderId + "/confirm")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{}"));
	}

	private String orderStatus() {
		return this.jdbc.sql("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
	}

	private String customerPayment() {
		return "/api/customer/v1/orders/" + this.orderId + "/payment";
	}

	private String staffPayment() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

}

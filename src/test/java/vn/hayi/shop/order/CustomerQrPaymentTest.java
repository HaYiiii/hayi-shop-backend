package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.payment.PaymentConfigFixtures;

/**
 * A Customer pays a {@code MANUAL_QR_TRANSFER} Order by VietQR (BE #159, API 05 §1–§2, Payment §9.7, Decision BD2):
 * the QR transaction use case and the PNG endpoint, through the customer API on MySQL.
 */
class CustomerQrPaymentTest extends CustomerOrderTestSupport {

	static final String TRANSACTION_CODE = "HYPAY[0-9A-HJKMNP-TV-Z]{8}";

	@AfterEach
	void thawClock() {
		this.clock.reset();
	}

	@Test
	void aQrAsksForTheMissingDepositUntilItsTimeRunsOut() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "FIXED", 50_000L);
		String orderId = placeQrOrder();
		this.clock.freeze();
		Instant now = this.clock.instant();

		MockHttpServletResponse created = requestQr(orderId, UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		String transactionId = JsonPath.read(body, "$.transactionId");
		String code = JsonPath.read(body, "$.transactionCode");
		assertThat(code).matches(TRANSACTION_CODE);
		assertThat(JsonPath.<Integer>read(body, "$.amount")).isEqualTo(50_000);
		assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt"))).isEqualTo(now.plus(Duration.ofMinutes(30)));
		assertThat(JsonPath.<String>read(body, "$.transferContent")).isEqualTo(code);
		assertThat(JsonPath.<String>read(body, "$.receiver.bankCode")).isEqualTo("VCB");
		assertThat(JsonPath.<String>read(body, "$.receiver.bankName")).isEqualTo("Vietcombank");
		assertThat(JsonPath.<String>read(body, "$.receiver.accountNo")).isEqualTo("0123456789");
		assertThat(JsonPath.<String>read(body, "$.receiver.accountName")).isEqualTo("NGUYEN VAN A");
		assertThat(JsonPath.<String>read(body, "$.qrPayload")).startsWith("000201010212")
			.contains("0006970436" + "01100123456789", "540550000", "0813" + code);
		assertThat(JsonPath.<String>read(body, "$.qrImageUrl")).isEqualTo(
				"/api/customer/v1/orders/" + orderId + "/payment/qr-transactions/" + transactionId + "/qr.png");
		assertThat(row("SELECT method, amount, status, transaction_code FROM pay_payment_transaction"
				+ " WHERE id = UUID_TO_BIN(?)", transactionId))
			.containsEntry("method", "MANUAL_QR_TRANSFER").containsEntry("amount", 50_000L)
			.containsEntry("status", "CREATED").containsEntry("transaction_code", code);
	}

	@Test
	void withNothingToPrepayTheQrIsForTheWholeOutstanding() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "NOT_REQUIRED", null, null);
		String orderId = placeQrOrder();

		MockHttpServletResponse created = requestQr(orderId, UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.amount")).isEqualTo(140_000);
	}

	@Test
	void askingAgainWhileTheQrIsValidGivesTheSameOne() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		UUID key = UUID.randomUUID();
		String first = requestQr(orderId, key).getContentAsString();

		MockHttpServletResponse replayed = requestQr(orderId, key);
		MockHttpServletResponse again = requestQr(orderId, UUID.randomUUID());

		assertThat(replayed.getStatus()).isEqualTo(201);
		assertThat(replayed.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(again.getContentAsString(), "$.transactionId"))
			.isEqualTo(JsonPath.read(first, "$.transactionId"));
		assertThat(JsonPath.<Integer>read(again.getContentAsString(), "$.amount")).isEqualTo(140_000);
		assertThat(transactions(orderId)).isEqualTo(1);
	}

	@Test
	void aLapsedQrIsExpiredAndReplaced() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		this.jdbc.sql("UPDATE pay_payment_method_config SET transaction_ttl_minutes = 5 WHERE branch_id = UUID_TO_BIN(?)")
			.params(this.branch.toString())
			.update();
		String orderId = placeQrOrder();
		this.clock.freeze();
		String first = JsonPath.read(requestQr(orderId, UUID.randomUUID()).getContentAsString(), "$.transactionId");

		this.clock.advance(Duration.ofMinutes(6));
		MockHttpServletResponse replaced = requestQr(orderId, UUID.randomUUID());

		assertThat(replaced.getStatus()).as(replaced.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<String>read(replaced.getContentAsString(), "$.transactionId")).isNotEqualTo(first);
		assertThat(row("SELECT status FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)", first))
			.containsEntry("status", "EXPIRED");
		assertThat(transactions(orderId)).isEqualTo(2);
	}

	@Test
	void thePaymentShowsItsTransactions() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "PERCENTAGE", 5000L);
		String orderId = placeQrOrder();
		String qr = requestQr(orderId, UUID.randomUUID()).getContentAsString();

		MockHttpServletResponse payment = perform(this.customer, get(payment(orderId)));

		assertThat(payment.getStatus()).as(payment.getContentAsString()).isEqualTo(200);
		String body = payment.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.orderId")).isEqualTo(orderId);
		assertThat(JsonPath.<String>read(body, "$.orderCode")).matches("HY\\d{6}[0-9A-HJKMNP-TV-Z]{5}");
		assertThat(JsonPath.<String>read(body, "$.method")).isEqualTo("MANUAL_QR_TRANSFER");
		assertThat(JsonPath.<String>read(body, "$.prepaymentRequirement")).isEqualTo("PARTIAL_PREPAYMENT_REQUIRED");
		assertThat(JsonPath.<Integer>read(body, "$.payableAmount")).isEqualTo(140_000);
		assertThat(JsonPath.<Integer>read(body, "$.requiredPrepaymentAmount")).isEqualTo(70_000);
		assertThat(JsonPath.<Integer>read(body, "$.verifiedNetPaidAmount")).isZero();
		assertThat(JsonPath.<Integer>read(body, "$.outstandingAmount")).isEqualTo(140_000);
		assertThat(JsonPath.<String>read(body, "$.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<String>read(body, "$.workflowState")).isEqualTo("NONE");
		assertThat(JsonPath.<String>read(body, "$.paymentDueAt")).isNotNull();
		assertThat(JsonPath.<List<String>>read(body, "$.transactions[*].transactionId"))
			.containsExactly(JsonPath.<String>read(qr, "$.transactionId"));
		assertThat(JsonPath.<String>read(body, "$.transactions[0].status")).isEqualTo("CREATED");
		assertThat(JsonPath.<Integer>read(body, "$.transactions[0].amount")).isEqualTo(70_000);
		assertThat(JsonPath.<List<Object>>read(body, "$.refunds")).isEmpty();
	}

	@Test
	void theQrImageIsAPngOfThePayload() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		String qr = requestQr(orderId, UUID.randomUUID()).getContentAsString();

		MockHttpServletResponse image = perform(this.customer, get(JsonPath.<String>read(qr, "$.qrImageUrl")));

		assertThat(image.getStatus()).isEqualTo(200);
		assertThat(image.getContentType()).isEqualTo(MediaType.IMAGE_PNG_VALUE);
		assertThat(image.getHeader("Cache-Control")).isEqualTo("no-cache, private");
		assertThat(decode(image.getContentAsByteArray())).isEqualTo(JsonPath.read(qr, "$.qrPayload"));
	}

	@Test
	void anExpiredQrIsNotDrawnAgain() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		this.jdbc.sql("UPDATE pay_payment_method_config SET transaction_ttl_minutes = 5 WHERE branch_id = UUID_TO_BIN(?)")
			.params(this.branch.toString())
			.update();
		String orderId = placeQrOrder();
		this.clock.freeze();
		String qr = requestQr(orderId, UUID.randomUUID()).getContentAsString();

		this.clock.advance(Duration.ofMinutes(6));

		assertProblem(perform(this.customer, get(JsonPath.<String>read(qr, "$.qrImageUrl"))), 409,
				"PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void concurrentRequestsWithDifferentKeysOpenOneTransaction() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		int threads = 6;
		CountDownLatch start = new CountDownLatch(1);
		List<MockHttpServletResponse> responses = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			List<Future<MockHttpServletResponse>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					start.await();
					return requestQr(orderId, UUID.randomUUID());
				}));
			}
			start.countDown();
			for (Future<MockHttpServletResponse> result : results) {
				responses.add(result.get(60, TimeUnit.SECONDS));
			}
		}

		assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200, 201)
			.containsOnlyOnce(201);
		assertThat(transactions(orderId)).isEqualTo(1);
	}

	@Test
	void anotherCustomersOrderIsNotFound() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		String qr = requestQr(orderId, UUID.randomUUID()).getContentAsString();
		Customer stranger = signIn("Người lạ");

		assertProblem(perform(stranger, get(payment(orderId))), 404, "ORDER_NOT_FOUND");
		assertProblem(perform(stranger, post(payment(orderId) + "/qr-transactions")
			.header("Idempotency-Key", UUID.randomUUID().toString())), 404, "ORDER_NOT_FOUND");
		assertProblem(perform(stranger, get(JsonPath.<String>read(qr, "$.qrImageUrl"))), 404, "ORDER_NOT_FOUND");
	}

	@Test
	void aTransactionOfAnotherOrderIsNotFound() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String first = placeQrOrder();
		String qr = requestQr(first, UUID.randomUUID()).getContentAsString();
		String second = placeQrOrder();

		MockHttpServletResponse image = perform(this.customer, get(payment(second) + "/qr-transactions/"
				+ JsonPath.read(qr, "$.transactionId") + "/qr.png"));

		assertProblem(image, 404, "PAYMENT_TRANSACTION_NOT_FOUND");
	}

	@Test
	void anOrderPaidAtTheStoreHasNoQr() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		assertProblem(requestQr(orderId, UUID.randomUUID()), 422, "PAYMENT_METHOD_NOT_AVAILABLE");
	}

	@Test
	void aCancelledOrderHasNoQr() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		MockHttpServletResponse cancelled = perform(this.customer, post("/api/customer/v1/orders/" + orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);

		assertProblem(requestQr(orderId, UUID.randomUUID()), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void aPaymentInReviewGetsNoQrNotEvenTheValidOne() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		assertThat(requestQr(orderId, UUID.randomUUID()).getStatus()).isEqualTo(201);
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'REVIEW_REQUIRED' WHERE order_id = UUID_TO_BIN(?)")
			.params(orderId)
			.update();

		assertProblem(requestQr(orderId, UUID.randomUUID()), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void pastThePaymentDueTimeWithTheDepositMissingThereIsNoQr() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		assertThat(requestQr(orderId, UUID.randomUUID()).getStatus()).isEqualTo(201);

		// Due passed, not yet flagged REVIEW_REQUIRED by the Payment Expiry job (the session outlives no clock jump).
		this.jdbc.sql("UPDATE pay_payment SET payment_due_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND"
				+ " WHERE order_id = UUID_TO_BIN(?)").params(orderId).update();

		assertProblem(requestQr(orderId, UUID.randomUUID()), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void aPaidOrderHasNothingLeftToTransfer() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = payable_amount, settlement_status = 'PAID'"
				+ " WHERE order_id = UUID_TO_BIN(?)").params(orderId).update();

		assertProblem(requestQr(orderId, UUID.randomUUID()), 409, "PAYMENT_ALREADY_SETTLED");
	}

	@Test
	void aQrNeedsAnIdempotencyKey() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		String orderId = placeQrOrder();

		assertProblem(requestQr(orderId, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
		assertThat(transactions(orderId)).isZero();
	}

	/** Two lattes (140 000 ₫) paid by QR transfer. */
	private String placeQrOrder() throws Exception {
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);
		MockHttpServletResponse created = create(this.customer,
				order(this.branch, preview, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		convertCart(orderId);
		return orderId;
	}

	private MockHttpServletResponse requestQr(String orderId, UUID key) throws Exception {
		var request = post(payment(orderId) + "/qr-transactions");
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(this.customer, request);
	}

	private static String payment(String orderId) {
		return "/api/customer/v1/orders/" + orderId + "/payment";
	}

	private long transactions(String orderId) {
		return count("SELECT COUNT(*) FROM pay_payment_transaction t JOIN pay_payment p ON p.id = t.payment_id"
				+ " WHERE p.order_id = UUID_TO_BIN(?)", orderId);
	}

	private static String decode(byte[] png) throws Exception {
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
		int[] pixels = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
		return new QRCodeReader()
			.decode(new BinaryBitmap(
					new HybridBinarizer(new RGBLuminanceSource(image.getWidth(), image.getHeight(), pixels))))
			.getText();
	}

}

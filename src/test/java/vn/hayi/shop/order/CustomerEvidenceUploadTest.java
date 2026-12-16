package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.StorageTestcontainersConfiguration;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * A Customer uploads a transfer screenshot or receipt as payment evidence (BE #160, API 06 §1 customer surface,
 * Storage §18.7): private, 5 MB, jpeg/png/webp/pdf. Runs against a real SeaweedFS.
 */
@Import(StorageTestcontainersConfiguration.class)
class CustomerEvidenceUploadTest extends CustomerOrderTestSupport {

	static final String UPLOADS = "/api/customer/v1/uploads";

	static final HttpClient HTTP = HttpClient.newHttpClient();

	static final byte[] PDF = "%PDF-1.7\n1 0 obj << >> endobj\ntrailer << >>\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);

	@Test
	void aPdfReceiptIsPrivateAndActive() throws Exception {
		MockHttpServletResponse created = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF);

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		String id = JsonPath.read(body, "$.storedObjectId");
		assertThat(JsonPath.<String>read(body, "$.upload.url")).contains("hayi-private-test/payment-evidence/")
			.contains(id + ".pdf");
		assertThat(JsonPath.<List<String>>read(body, "$.constraints.allowedMimeTypes"))
			.containsExactly("image/jpeg", "image/png", "image/webp", "application/pdf");
		put(created, PDF);

		MockHttpServletResponse done = finalizeUpload(this.customer, id);

		assertThat(done.getStatus()).as(done.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(done.getContentAsString(), "$.status")).isEqualTo("ACTIVE");
		assertThat(JsonPath.<String>read(done.getContentAsString(), "$.detectedMimeType")).isEqualTo("application/pdf");
		assertThat(JsonPath.<Object>read(done.getContentAsString(), "$.width")).isNull();
		assertThat(JsonPath.<Object>read(done.getContentAsString(), "$.publicUrl")).isNull();
		assertThat(row("SELECT visibility, purpose, bucket FROM sto_stored_object WHERE id = UUID_TO_BIN(?)", id))
			.containsEntry("visibility", "PRIVATE").containsEntry("purpose", "PAYMENT_EVIDENCE")
			.containsEntry("bucket", "hayi-private-test");
		URI anonymous = URI.create(JsonPath.<String>read(body, "$.upload.url").replaceAll("\\?.*$", ""));
		HttpResponse<byte[]> read = HTTP.send(HttpRequest.newBuilder(anonymous).GET().build(),
				HttpResponse.BodyHandlers.ofByteArray());
		assertThat(read.statusCode()).as("the private bucket is never read anonymously").isGreaterThanOrEqualTo(400);
	}

	@Test
	void aScreenshotIsMeasured() throws Exception {
		byte[] png = png(4, 3);
		MockHttpServletResponse created = intent(this.customer, "PAYMENT_EVIDENCE", "image/png", png);
		put(created, png);

		String done = finalizeUpload(this.customer, JsonPath.read(created.getContentAsString(), "$.storedObjectId"))
			.getContentAsString();

		assertThat(JsonPath.<String>read(done, "$.status")).isEqualTo("ACTIVE");
		assertThat(JsonPath.<Integer>read(done, "$.width")).isEqualTo(4);
	}

	@Test
	void customersUploadOnlyPaymentEvidence() throws Exception {
		assertProblem(intent(this.customer, "PRODUCT_IMAGE", "image/png", png(2, 2)), 400, "VALIDATION_FAILED");
		assertProblem(intent(this.customer, "PAYMENT_EVIDENCE", "image/gif", png(2, 2)), 400, "VALIDATION_FAILED");
	}

	@Test
	void bytesThatAreNotThePdfDeclaredFail() throws Exception {
		byte[] text = "a plain text file".getBytes(StandardCharsets.UTF_8);
		MockHttpServletResponse created = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", text);
		put(created, text);

		assertProblem(finalizeUpload(this.customer, JsonPath.read(created.getContentAsString(), "$.storedObjectId")),
				422, "UPLOAD_MIME_MISMATCH");
	}

	@Test
	void onlyTheUploaderMayFinalize() throws Exception {
		MockHttpServletResponse created = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF);
		put(created, PDF);
		Customer other = signIn("Người khác");

		assertProblem(finalizeUpload(other, JsonPath.read(created.getContentAsString(), "$.storedObjectId")), 403,
				"PERMISSION_DENIED");
	}

	// --- per-Customer limits (BE #173) ----------------------------------------------------------------------------

	@Test
	void aSixthOpenUploadWaitsUntilTheFirstExpires() throws Exception {
		this.clock.freezeAt(Instant.now().truncatedTo(ChronoUnit.MILLIS));
		try {
			for (int i = 0; i < 5; i++) {
				assertThat(intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF).getStatus()).isEqualTo(201);
			}

			MockHttpServletResponse refused = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF);

			assertProblem(refused, 429, "RATE_LIMITED");
			assertThat(refused.getHeader("Retry-After")).as("the first intent expires in 10 minutes").isEqualTo("600");
			assertThat(intent(signIn("Khách khác"), "PAYMENT_EVIDENCE", "application/pdf", PDF).getStatus())
				.as("other customers are not affected")
				.isEqualTo(201);

			this.clock.advance(Duration.ofMinutes(10));
			this.customer = signInAgain(this.customer);
			assertThat(intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF).getStatus())
				.as("expired intents are no longer open")
				.isEqualTo(201);
		}
		finally {
			this.clock.reset();
		}
	}

	@Test
	void aTwentyFirstUploadInAnHourWaitsForTheWindowToEnd() throws Exception {
		this.clock.freezeAt(Instant.now().truncatedTo(ChronoUnit.MILLIS));
		try {
			for (int i = 0; i < 20; i++) {
				MockHttpServletResponse created = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF);
				assertThat(created.getStatus()).as("intent %d", i + 1).isEqualTo(201);
				closed(JsonPath.read(created.getContentAsString(), "$.storedObjectId"));
			}

			MockHttpServletResponse refused = intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF);

			assertProblem(refused, 429, "RATE_LIMITED");
			assertThat(refused.getHeader("Retry-After")).as("the window started with the first intent").isEqualTo("3600");

			this.clock.advance(Duration.ofHours(1));
			this.customer = signInAgain(this.customer);
			assertThat(intent(this.customer, "PAYMENT_EVIDENCE", "application/pdf", PDF).getStatus()).isEqualTo(201);
		}
		finally {
			this.clock.reset();
		}
	}

	/** The same Customer with a fresh session, after the clock moved past the access token's life. */
	private Customer signInAgain(Customer customer) throws Exception {
		MockHttpServletResponse login = this.mvc.perform(post("/api/customer/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"phone\": \"0%s\", \"password\": \"ca phe sua da\"}".formatted(customer.phone().substring(3))))
			.andReturn()
			.getResponse();
		assertThat(login.getStatus()).as(login.getContentAsString()).isEqualTo(200);
		return new Customer(customer.customerId(), customer.phone(), login.getCookie("hy_c_at").getValue(),
				login.getCookie("hy_c_csrf").getValue());
	}

	/** As if finalize had failed: the intent no longer counts as open. */
	private void closed(String storedObjectId) {
		this.jdbc.sql("UPDATE sto_stored_object SET status = 'FAILED' WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(storedObjectId)))
			.update();
	}

	private MockHttpServletResponse intent(Customer customer, String purpose, String contentType, byte[] bytes)
			throws Exception {
		return perform(customer, post(UPLOADS).contentType(MediaType.APPLICATION_JSON).content("""
				{"purpose": "%s", "fileName": "chuyen-khoan", "contentType": "%s", "sizeBytes": %d, "checksumSha256": "%s"}
				""".formatted(purpose, contentType, bytes.length, sha256(bytes))));
	}

	private MockHttpServletResponse finalizeUpload(Customer customer, String id) throws Exception {
		return perform(customer, post(UPLOADS + "/" + id + "/finalize"));
	}

	private static void put(MockHttpServletResponse intent, byte[] bytes) throws Exception {
		assertThat(intent.getStatus()).as(intent.getContentAsString()).isEqualTo(201);
		String body = intent.getContentAsString();
		HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(JsonPath.read(body, "$.upload.url")))
			.header("Content-Type", JsonPath.read(body, "$.upload.headers.Content-Type"))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
			.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
	}

	private static byte[] png(int width, int height) throws Exception {
		BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertThat(ImageIO.write(image, "png", out)).isTrue();
		return out.toByteArray();
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

}

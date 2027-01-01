package vn.hayi.shop.expense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StorageTestcontainersConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.time.BranchTime;
import vn.hayi.shop.storage.application.StorageCleanup;

/**
 * The photo of a bill: uploaded as a private {@code EXPENSE_RECEIPT}, attached to an expense, read through a signed URL
 * and removed once no expense references it (Expense §16B.2, API 06 §1, API 18 §1, Decision BP2). Real SeaweedFS.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, StorageTestcontainersConfiguration.class,
		MutableClockConfiguration.class, IdentityFixtures.class })
class ExpenseReceiptTest {

	static final String BACKOFFICE = "/api/backoffice/v1";

	static final HttpClient HTTP = HttpClient.newHttpClient();

	static final byte[] PDF = "%PDF-1.7\n% hoá đơn\n".getBytes(StandardCharsets.UTF_8);

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	StorageCleanup cleanup;

	BackofficeAuth auth;

	Session admin;

	@BeforeEach
	void setUp() {
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void aReceiptIsUploadedAttachedAndReadThroughAShortLivedUrl() throws Exception {
		String receipt = activeReceipt("EXPENSE_RECEIPT");

		MockHttpServletResponse created = create(receipt);

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<String>read(created.getContentAsString(), "$.receiptObjectId")).isEqualTo(receipt);
		String id = JsonPath.read(created.getContentAsString(), "$.expenseId");

		MockHttpServletResponse link = receiptOf(this.admin, id);
		assertThat(link.getStatus()).as(link.getContentAsString()).isEqualTo(200);
		assertThat(link.getHeader("Cache-Control")).contains("no-store");
		String url = JsonPath.read(link.getContentAsString(), "$.url");
		assertThat(url).contains("hayi-private-test/expense-receipt/");
		assertThat(OffsetDateTime.parse(JsonPath.read(link.getContentAsString(), "$.expiresAt")).toInstant())
			.isBeforeOrEqualTo(this.clock.instant().plus(Duration.ofMinutes(5)));
		HttpResponse<byte[]> downloaded = HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
				HttpResponse.BodyHandlers.ofByteArray());
		assertThat(downloaded.body()).isEqualTo(PDF);
	}

	@Test
	void anEditAttachesReplacesAndClearsTheReceiptWithAudit() throws Exception {
		String id = JsonPath.read(create(null).getContentAsString(), "$.expenseId");
		assertProblem(receiptOf(this.admin, id), 404, "EXPENSE_RECEIPT_NOT_FOUND");
		String first = activeReceipt("EXPENSE_RECEIPT");
		String second = activeReceipt("EXPENSE_RECEIPT");

		assertThat(edit(id, 0, "{\"receiptObjectId\": \"%s\"}".formatted(first)).getStatus()).isEqualTo(200);
		assertThat(edit(id, 1, "{\"receiptObjectId\": \"%s\"}".formatted(second)).getStatus()).isEqualTo(200);
		// Sending the receipt it already has changes nothing.
		assertThat(edit(id, 2, "{\"receiptObjectId\": \"%s\"}".formatted(second)).getHeader("ETag"))
			.isEqualTo("\"v2\"");
		MockHttpServletResponse cleared = edit(id, 2, "{\"receiptObjectId\": null}");

		assertThat(cleared.getStatus()).as(cleared.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Object>read(cleared.getContentAsString(), "$.receiptObjectId")).isNull();
		assertThat(this.jdbc.sql("""
				SELECT CONCAT(IFNULL(CAST(old_value AS CHAR), ''), ' -> ', CAST(new_value AS CHAR)) FROM aud_audit_log
				WHERE entity_id = ? AND action = 'EXPENSE_UPDATE'
				""").param(UuidBinary.toBytes(UUID.fromString(id))).query(String.class).list())
			.hasSize(3)
			.anySatisfy(change -> assertThat(change).contains(first, second));
	}

	/** A stored receipt that is no longer usable must not block edits of the other fields. */
	@Test
	void anEditChecksOnlyANewlySentReceipt() throws Exception {
		String receipt = activeReceipt("EXPENSE_RECEIPT");
		String id = JsonPath.read(create(receipt).getContentAsString(), "$.expenseId");
		this.jdbc.sql("UPDATE sto_stored_object SET status = 'QUARANTINED' WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(receipt)))
			.update();

		assertThat(edit(id, 0, "{\"amount\": 2000}").getStatus()).isEqualTo(200);
		assertProblem(receiptOf(this.admin, id), 404, "EXPENSE_RECEIPT_NOT_FOUND");
	}

	@Test
	void anUnknownUnfinishedOrOtherPurposeObjectIsNoReceipt() throws Exception {
		String image = activeReceipt("REFUND_EVIDENCE");
		String pending = JsonPath.read(intent(this.admin, "EXPENSE_RECEIPT", "application/pdf", PDF)
			.getContentAsString(), "$.storedObjectId");
		String id = JsonPath.read(create(null).getContentAsString(), "$.expenseId");

		for (String unusable : new String[] { UUID.randomUUID().toString(), image, pending }) {
			assertProblem(create(unusable), 404, "EXPENSE_RECEIPT_NOT_FOUND");
			assertProblem(edit(id, 0, "{\"receiptObjectId\": \"%s\"}".formatted(unusable)), 404,
					"EXPENSE_RECEIPT_NOT_FOUND");
		}
		assertProblem(receiptOf(this.admin, UUID.randomUUID().toString()), 404, "EXPENSE_NOT_FOUND");
	}

	@Test
	void wrongTypeOrSizeIsRefused() throws Exception {
		assertProblem(intent(this.admin, "EXPENSE_RECEIPT", "image/gif", PDF), 400, "VALIDATION_FAILED");
		assertProblem(this.auth.perform(post(BACKOFFICE + "/uploads").contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"purpose": "EXPENSE_RECEIPT", "fileName": "bill.pdf", "contentType": "application/pdf",
					 "sizeBytes": 5242881, "checksumSha256": "%s"}
					""".formatted(sha256(PDF))), this.admin, true), 400, "VALIDATION_FAILED");
	}

	@Test
	void uploadingAndViewingNeedTheStoreWidePermission() throws Exception {
		String id = JsonPath.read(create(activeReceipt("EXPENSE_RECEIPT")).getContentAsString(), "$.expenseId");
		for (String role : new String[] { "ADMIN", "MANAGER" }) {
			UUID user = this.fixtures.branchStaff();
			this.fixtures.assignToBranch(user, UUID.randomUUID(), role);
			Session session = this.fixtures.openSession(user);

			assertProblem(intent(session, "EXPENSE_RECEIPT", "application/pdf", PDF), 403, "PERMISSION_DENIED");
			assertProblem(receiptOf(session, id), 403, "PERMISSION_DENIED");
		}
	}

	/** Losing the store role between the upload and the finalize (BP2): a Branch role does not carry it through. */
	@Test
	void finalizingAReceiptNeedsTheStoreWidePermissionToo() throws Exception {
		UUID user = this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail());
		Session session = this.fixtures.openSession(user);
		MockHttpServletResponse created = intent(session, "EXPENSE_RECEIPT", "application/pdf", PDF);
		put(created, PDF);
		String receipt = JsonPath.read(created.getContentAsString(), "$.storedObjectId");
		this.jdbc.sql("DELETE FROM iam_user_store_role WHERE user_id = ?")
			.param(UuidBinary.toBytes(user))
			.update();
		UUID branch = UUID.randomUUID();
		this.jdbc.sql("""
				INSERT INTO stf_staff_profile (id, user_id, employee_code, full_name, status, created_at, updated_at)
				VALUES (UUID_TO_BIN(UUID()), ?, ?, 'Quản lý', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
				""").params(UuidBinary.toBytes(user), "R" + UUID.randomUUID().toString().substring(0, 8)).update();
		this.fixtures.assignToBranch(user, branch, "MANAGER");

		assertProblem(finalizeUpload(session, receipt), 403, "PERMISSION_DENIED");
	}

	@Test
	void theCleanupRemovesOnlyReceiptsNoExpenseReferences() throws Exception {
		String kept = activeReceipt("EXPENSE_RECEIPT");
		String keptByVoided = activeReceipt("EXPENSE_RECEIPT");
		String replaced = activeReceipt("EXPENSE_RECEIPT");
		String neverAttached = activeReceipt("EXPENSE_RECEIPT");
		create(kept);
		String voided = JsonPath.read(create(keptByVoided).getContentAsString(), "$.expenseId");
		this.auth.perform(post(BACKOFFICE + "/expenses/" + voided + "/void").contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", "\"v0\"")
			.content("{\"reason\": \"nhầm\"}"), this.admin, true);
		String edited = JsonPath.read(create(replaced).getContentAsString(), "$.expenseId");
		assertThat(edit(edited, 0, "{\"receiptObjectId\": null}").getStatus()).isEqualTo(200);

		this.clock.advance(Duration.ofDays(8));
		this.cleanup.cleanOrphans();

		assertThat(status(kept)).isEqualTo("ACTIVE");
		assertThat(status(keptByVoided)).as("a voided entry keeps its bill").isEqualTo("ACTIVE");
		assertThat(status(replaced)).isEqualTo("DELETED");
		assertThat(status(neverAttached)).isEqualTo("DELETED");
	}

	private String activeReceipt(String purpose) throws Exception {
		MockHttpServletResponse created = intent(this.admin, purpose, "application/pdf", PDF);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		put(created, PDF);
		String id = JsonPath.read(created.getContentAsString(), "$.storedObjectId");
		MockHttpServletResponse done = finalizeUpload(this.admin, id);
		assertThat(done.getStatus()).as(done.getContentAsString()).isEqualTo(200);
		return id;
	}

	private MockHttpServletResponse intent(Session session, String purpose, String contentType, byte[] bytes)
			throws Exception {
		return this.auth.perform(post(BACKOFFICE + "/uploads").contentType(MediaType.APPLICATION_JSON).content("""
				{"purpose": "%s", "fileName": "bill.pdf", "contentType": "%s", "sizeBytes": %d, "checksumSha256": "%s"}
				""".formatted(purpose, contentType, bytes.length, sha256(bytes))), session, true);
	}

	private static void put(MockHttpServletResponse intent, byte[] bytes) throws Exception {
		String body = intent.getContentAsString();
		HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(JsonPath.read(body, "$.upload.url")))
			.header("Content-Type", JsonPath.read(body, "$.upload.headers.Content-Type"))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
			.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
	}

	private MockHttpServletResponse finalizeUpload(Session session, String id) throws Exception {
		return this.auth.perform(post(BACKOFFICE + "/uploads/" + id + "/finalize"), session, true);
	}

	private MockHttpServletResponse create(String receiptObjectId) throws Exception {
		return this.auth.perform(post(BACKOFFICE + "/expenses").contentType(MediaType.APPLICATION_JSON).content("""
				{"paidOn": "%s", "category": "SUPPLIES", "amount": 1000, "receiptObjectId": %s}
				""".formatted(BranchTime.localDate(this.clock.instant(), BranchTime.DEFAULT_ZONE),
				(receiptObjectId != null) ? "\"" + receiptObjectId + "\"" : "null")), this.admin, true);
	}

	private MockHttpServletResponse edit(String id, int version, String json) throws Exception {
		return this.auth.perform(patch(BACKOFFICE + "/expenses/" + id).contentType("application/merge-patch+json")
			.header("If-Match", "\"v" + version + "\"")
			.content(json), this.admin, true);
	}

	private MockHttpServletResponse receiptOf(Session session, String expenseId) throws Exception {
		return this.auth.perform(get(BACKOFFICE + "/expenses/" + expenseId + "/receipt"), session, false);
	}

	private String status(String storedObjectId) {
		return this.jdbc.sql("SELECT status FROM sto_stored_object WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(storedObjectId)))
			.query(String.class)
			.single();
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}

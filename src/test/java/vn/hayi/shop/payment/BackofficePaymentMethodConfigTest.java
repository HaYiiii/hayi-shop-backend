package vn.hayi.shop.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.payment.api.PaymentMethodConfigs;
import vn.hayi.shop.payment.api.PaymentMethodConfigs.EffectivePaymentMethod;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * The Owner configures which payment methods a Branch offers: the QR receiver, prepayment and deadlines (API 05 §3.5,
 * Payment §9.5–9.8). Same context as the other Backoffice config tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
class BackofficePaymentMethodConfigTest {

	static final String BRANCHES = "/api/backoffice/v1/branches";

	static final String QR = """
			{"isEnabled": true, "prepaymentRequirement": "PARTIAL_PREPAYMENT_REQUIRED",
			 "deposit": {"type": "PERCENTAGE", "value": 5000}, "dueMinutes": 15, "reviewGraceMinutes": 60,
			 "transactionTtlMinutes": 30,
			 "qrReceiver": {"bankCode": "VCB", "accountNo": "0123456789", "accountName": "NGUYEN VAN A"}}
			""";

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PaymentMethodConfigs effectiveConfigs;

	BackofficeAuth auth;

	Session owner;

	String branchId;

	@BeforeEach
	void setUp() throws Exception {
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		UUID adminId = this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail());
		this.owner = this.fixtures.openSteppedUpSession(adminId);
		this.branchId = createBranch();
	}

	@Test
	void newBranchOffersPayAtStoreAndNotQr() throws Exception {
		MockHttpServletResponse configs = configs(this.owner);

		assertThat(configs.getStatus()).as(configs.getContentAsString()).isEqualTo(200);
		String body = configs.getContentAsString();
		assertThat(JsonPath.<List<String>>read(body, "$.items[*].method")).containsExactly("PAY_AT_STORE",
				"MANUAL_QR_TRANSFER");
		assertThat(JsonPath.<List<Boolean>>read(body, "$.items[*].isEnabled")).containsExactly(true, false);
		assertThat(JsonPath.<String>read(body, "$.items[0].prepaymentRequirement")).isEqualTo("NOT_REQUIRED");
		assertThat(JsonPath.<Object>read(body, "$.items[1].qrReceiver")).isNull();
		assertThat(JsonPath.<Object>read(body, "$.items[1].orderType")).isNull();
		assertThat(JsonPath.<List<Integer>>read(body, "$.items[*].version")).containsExactly(0, 0);
	}

	@Test
	void ownerTurnsOnQrWithReceiverAndDeposit() throws Exception {
		MockHttpServletResponse saved = replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR);

		assertThat(saved.getStatus()).as(saved.getContentAsString()).isEqualTo(200);
		assertThat(saved.getHeader("ETag")).isEqualTo("\"v1\"");
		String body = saved.getContentAsString();
		assertThat(JsonPath.<Boolean>read(body, "$.isEnabled")).isTrue();
		assertThat(JsonPath.<String>read(body, "$.deposit.type")).isEqualTo("PERCENTAGE");
		assertThat(JsonPath.<Integer>read(body, "$.deposit.value")).isEqualTo(5000);
		assertThat(JsonPath.<String>read(body, "$.qrReceiver.accountNo")).isEqualTo("0123456789");
		assertThat(JsonPath.<Integer>read(configs(this.owner).getContentAsString(), "$.items[1].version"))
			.isEqualTo(1);

		List<Map<String, Object>> audits = audits();
		assertThat(audits).hasSize(1);
		Map<String, Object> newValue = JsonPath.read((String) audits.getFirst().get("new_value"), "$");
		assertThat(newValue).containsEntry("isEnabled", true)
			.containsEntry("prepaymentRequirement", "PARTIAL_PREPAYMENT_REQUIRED")
			.containsKeys("deposit", "qrReceiver")
			.doesNotContainKeys("dueMinutes", "reviewGraceMinutes", "transactionTtlMinutes");
	}

	@Test
	void checkoutReadsTheRulesInForce() throws Exception {
		UUID branch = UUID.fromString(this.branchId);
		assertThat(this.effectiveConfigs.effective(branch)).extracting(EffectivePaymentMethod::method,
				EffectivePaymentMethod::enabled)
			.containsExactly(tuple("PAY_AT_STORE", true), tuple("MANUAL_QR_TRANSFER", false));

		replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR);

		EffectivePaymentMethod qr = this.effectiveConfigs.effective(branch).get(1);
		assertThat(qr.enabled()).isTrue();
		assertThat(qr.prepaymentRequirement()).isEqualTo("PARTIAL_PREPAYMENT_REQUIRED");
		assertThat(qr.depositType()).isEqualTo("PERCENTAGE");
		assertThat(qr.depositValue()).isEqualTo(5000);
		assertThat(qr.dueMinutes()).isEqualTo(15);
		assertThat(qr.qrReceiver().bankCode()).isEqualTo("VCB");
	}

	@Test
	void identicalPutKeepsVersionAndIsNotAudited() throws Exception {
		replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR);

		MockHttpServletResponse same = replace(this.owner, "MANUAL_QR_TRANSFER", "\"v1\"", QR);

		assertThat(same.getStatus()).as(same.getContentAsString()).isEqualTo(200);
		assertThat(same.getHeader("ETag")).isEqualTo("\"v1\"");
		assertThat(audits()).hasSize(1);
	}

	@Test
	void ownerTurnsOffPayAtStore() throws Exception {
		MockHttpServletResponse saved = replace(this.owner, "PAY_AT_STORE", "\"v0\"", """
				{"isEnabled": false, "prepaymentRequirement": "NOT_REQUIRED"}
				""");

		assertThat(saved.getStatus()).as(saved.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Boolean>read(saved.getContentAsString(), "$.isEnabled")).isFalse();
		assertThat(JsonPath.<List<Boolean>>read(configs(this.owner).getContentAsString(), "$.items[*].isEnabled"))
			.containsExactly(false, false);
	}

	@Test
	void putRequiresStepUp() throws Exception {
		Session notSteppedUp = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));

		assertProblem(replace(notSteppedUp, "MANUAL_QR_TRANSFER", "\"v0\"", QR), 403, "STEP_UP_REQUIRED");
		assertThat(configs(notSteppedUp).getStatus()).isEqualTo(200);
		assertThat(audits()).isEmpty();
	}

	@Test
	void putRequiresCurrentIfMatch() throws Exception {
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", null, QR), 428, "PRECONDITION_REQUIRED");
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v1\"", QR), 412, "VERSION_CONFLICT");
		replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR);

		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR.replace("\"dueMinutes\": 15",
				"\"dueMinutes\": 20")), 412, "VERSION_CONFLICT");
	}

	@Test
	void concurrentFirstPutsLetOnlyOneWin() throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
			List<Future<Integer>> results = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				String json = QR.replace("\"dueMinutes\": 15", "\"dueMinutes\": " + (15 + i));
				results.add(pool.submit(() -> {
					start.await();
					return replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", json).getStatus();
				}));
			}
			start.countDown();
			List<Integer> statuses = new ArrayList<>();
			for (Future<Integer> result : results) {
				statuses.add(result.get(30, TimeUnit.SECONDS));
			}
			assertThat(statuses).containsExactlyInAnyOrder(200, 412);
		}
		assertThat(audits()).hasSize(1);
	}

	@Test
	void enabledQrWithoutReceiverIsRejectedWithItsField() throws Exception {
		MockHttpServletResponse invalid = replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", """
				{"isEnabled": true, "prepaymentRequirement": "PARTIAL_PREPAYMENT_REQUIRED",
				 "dueMinutes": 15, "reviewGraceMinutes": 60, "transactionTtlMinutes": 30}
				""");

		assertProblem(invalid, 422, "PAYMENT_CONFIG_INVALID");
		assertThat(JsonPath.<List<String>>read(invalid.getContentAsString(), "$.errors[*].field"))
			.containsExactly("deposit", "qrReceiver");
		assertThat(audits()).isEmpty();
	}

	@Test
	void percentageAboveOneHundredPercentIsRejected() throws Exception {
		MockHttpServletResponse invalid = replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"",
				QR.replace("\"value\": 5000", "\"value\": 10001"));

		assertProblem(invalid, 422, "PAYMENT_CONFIG_INVALID");
		assertThat(JsonPath.<List<String>>read(invalid.getContentAsString(), "$.errors[*].field"))
			.containsExactly("deposit.value");
	}

	@Test
	void onlyMvpMethodsForEveryOrderType() throws Exception {
		for (String method : List.of("COD", "pay_at_store", "FOO")) {
			MockHttpServletResponse response = replace(this.owner, method, "\"v0\"", QR);
			assertProblem(response, 422, "PAYMENT_CONFIG_INVALID");
			assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.errors[*].field")).as(method)
				.containsExactly("method");
		}
		MockHttpServletResponse perType = replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"",
				QR.replace("{\"isEnabled\"", "{\"orderType\": \"GROUP\", \"isEnabled\""));
		assertProblem(perType, 422, "PAYMENT_CONFIG_INVALID");
		assertThat(JsonPath.<List<String>>read(perType.getContentAsString(), "$.errors[*].field"))
			.containsExactly("orderType");
	}

	@Test
	void malformedBodyIsAValidationError() throws Exception {
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"",
				QR.replace("\"PARTIAL_PREPAYMENT_REQUIRED\"", "\"SOME\"")), 400, "VALIDATION_FAILED");
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"",
				QR.replace("\"0123456789\"", "\"01-23\"")), 400, "VALIDATION_FAILED");
	}

	@Test
	void unknownBranchIsNotFound() throws Exception {
		this.branchId = UUID.randomUUID().toString();

		assertProblem(configs(this.owner), 404, "BRANCH_NOT_FOUND");
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR), 404, "BRANCH_NOT_FOUND");
	}

	@Test
	void closedBranchConfigIsLocked() throws Exception {
		this.jdbc.sql("UPDATE brn_branch SET status = 'CLOSED' WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(this.branchId)))
			.update();

		assertThat(configs(this.owner).getStatus()).isEqualTo(200);
		assertProblem(replace(this.owner, "MANUAL_QR_TRANSFER", "\"v0\"", QR), 409, "BRANCH_INVALID_TRANSITION");
	}

	@Test
	void managerReadsOwnBranchButCannotConfigure() throws Exception {
		String other = createBranch();
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, UUID.fromString(this.branchId), "MANAGER");
		Session manager = this.fixtures.openSteppedUpSession(managerId);

		assertThat(configs(manager).getStatus()).isEqualTo(200);
		assertProblem(replace(manager, "MANUAL_QR_TRANSFER", "\"v0\"", QR), 403, "PERMISSION_DENIED");

		this.branchId = other;
		assertProblem(configs(manager), 403, "BRANCH_SCOPE_DENIED");
	}

	private MockHttpServletResponse configs(Session session) throws Exception {
		return this.auth.perform(get(BRANCHES + "/" + this.branchId + "/payment-method-configs"), session, false);
	}

	private MockHttpServletResponse replace(Session session, String method, String ifMatch, String json)
			throws Exception {
		MockHttpServletRequestBuilder request = put(BRANCHES + "/" + this.branchId + "/payment-method-configs/" + method)
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return this.auth.perform(request, session, true);
	}

	private List<Map<String, Object>> audits() {
		return this.jdbc
			.sql("SELECT CAST(old_value AS CHAR) AS old_value, CAST(new_value AS CHAR) AS new_value FROM aud_audit_log"
					+ " WHERE branch_id = ? AND action = 'PAYMENT_CONFIG_UPDATE' ORDER BY occurred_at, id")
			.param(UuidBinary.toBytes(UUID.fromString(this.branchId)))
			.query()
			.listOfRows();
	}

	private String createBranch() throws Exception {
		String code = "T-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		MockHttpServletResponse created = this.auth.perform(post(BRANCHES).contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi test", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(code)), this.owner, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}

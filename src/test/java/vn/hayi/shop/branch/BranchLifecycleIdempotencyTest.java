package vn.hayi.shop.branch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * Branch lifecycle commands with an optional {@code Idempotency-Key} (BE #122, API README §7, Decision AY): a replay
 * neither transitions nor audits again; an error frees the key. Same context as {@link BackofficeBranchLifecycleTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class,
		BackofficeBranchLifecycleTest.FakeCommitmentsConfiguration.class })
class BranchLifecycleIdempotencyTest {

	static final String BRANCHES = "/api/backoffice/v1/branches";

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	BackofficeAuth auth;

	UUID adminId;

	Session admin;

	@BeforeEach
	void setUp() {
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.adminId = this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail());
		this.admin = this.fixtures.openSession(this.adminId);
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void closeTwiceWithTheSameKeyClosesOnceAndReplaysTheFirstAnswer() throws Exception {
		String branchId = createBranch();
		Session steppedUp = this.fixtures.openSteppedUpSession(this.adminId);
		String key = UUID.randomUUID().toString();

		MockHttpServletResponse first = command(branchId, "close", steppedUp, key);
		MockHttpServletResponse second = command(branchId, "close", steppedUp, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
		assertThat(first.getHeader("Idempotent-Replayed")).isNull();
		assertThat(second.getStatus()).as(second.getContentAsString()).isEqualTo(200);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getHeader("ETag")).isEqualTo(first.getHeader("ETag"));
		assertThat(JsonPath.<String>read(second.getContentAsString(), "$.status")).isEqualTo("CLOSED");
		assertThat(JsonPath.<String>read(second.getContentAsString(), "$.closedAt"))
			.isEqualTo(JsonPath.<String>read(first.getContentAsString(), "$.closedAt"));
		assertThat(audits(branchId, "BRANCH_CLOSE")).isEqualTo(1);
	}

	@Test
	void stepUpRefusalLeavesTheKeyFreeForTheResend() throws Exception {
		String branchId = createBranch();
		String key = UUID.randomUUID().toString();

		assertProblem(command(branchId, "close", this.admin, key), 403, "STEP_UP_REQUIRED");
		MockHttpServletResponse resent = command(branchId, "close", this.fixtures.openSteppedUpSession(this.adminId),
				key);

		assertThat(resent.getStatus()).as(resent.getContentAsString()).isEqualTo(200);
		assertThat(resent.getHeader("Idempotent-Replayed")).isNull();
		assertThat(audits(branchId, "BRANCH_CLOSE")).isEqualTo(1);
	}

	@Test
	void sameKeyForAnotherRequestIsRefused() throws Exception {
		String key = UUID.randomUUID().toString();
		assertThat(command(createBranch(), "activate", this.admin, key).getStatus()).isEqualTo(200);
		String other = createBranch();

		assertProblem(command(other, "activate", this.admin, key), 409, "IDEMPOTENCY_KEY_REUSED");
		assertThat(audits(other, "BRANCH_ACTIVATE")).isZero();
	}

	@Test
	void aFailedCommandFreesItsKey() throws Exception {
		String branchId = createBranch();
		String key = UUID.randomUUID().toString();

		assertProblem(command(branchId, "deactivate", this.admin, key), 409, "BRANCH_INVALID_TRANSITION");
		command(branchId, "activate", this.admin, null);
		MockHttpServletResponse retried = command(branchId, "deactivate", this.admin, key);

		assertThat(retried.getStatus()).as(retried.getContentAsString()).isEqualTo(200);
		assertThat(retried.getHeader("Idempotent-Replayed")).isNull();
		assertThat(audits(branchId, "BRANCH_DEACTIVATE")).isEqualTo(1);
	}

	@Test
	void aKeyThatIsNotAUuidIsInvalid() throws Exception {
		MockHttpServletResponse response = command(createBranch(), "activate", this.admin, "not-a-uuid");

		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].field"))
			.isEqualTo("Idempotency-Key");
	}

	@Test
	void withoutAKeyTheCommandRunsAsBefore() throws Exception {
		String branchId = createBranch();

		assertThat(command(branchId, "activate", this.admin, null).getStatus()).isEqualTo(200);
		assertProblem(command(branchId, "activate", this.admin, null), 409, "BRANCH_INVALID_TRANSITION");
	}

	private MockHttpServletResponse command(String branchId, String action, Session session, String key)
			throws Exception {
		MockHttpServletRequestBuilder request = post(BRANCHES + "/" + branchId + "/" + action);
		if (key != null) {
			request = request.header("Idempotency-Key", key);
		}
		return this.auth.perform(request, session, true);
	}

	private long audits(String branchId, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.param(UuidBinary.toBytes(UUID.fromString(branchId)))
			.param(action)
			.query(Long.class)
			.single();
	}

	private String createBranch() throws Exception {
		String code = "I-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		MockHttpServletRequestBuilder create = post(BRANCHES).contentType(MediaType.APPLICATION_JSON).content("""
				{"branchCode": "%s", "name": "HaYi test", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
				""".formatted(code));
		MockHttpServletResponse created = this.auth.perform(create, this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}

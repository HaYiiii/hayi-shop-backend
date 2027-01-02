package vn.hayi.shop.promotion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/** Admins configure Promotions and move them through their lifecycle (API 11 §1–3, Promotion §10.1–10.4). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
class BackofficePromotionTest {

	static final String BACKOFFICE = "/api/backoffice/v1";

	static final String PROMOTIONS = BACKOFFICE + "/promotions";

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	BackofficeAuth auth;

	Session admin;

	@BeforeEach
	void setUp() throws Exception {
		this.clock.reset();
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
	}

	/** The clock is shared by the Spring context: a test that moves it must not leave it moved. */
	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void createsADraftWithThePayloadOfApi11AndAuditsIt() throws Exception {
		String branch = branch();
		String code = code();
		MockHttpServletResponse created = create("""
				{"code": "%s", "name": "Giảm 10%% đơn đầu", "description": "Cho khách mới",
				 "activationType": "COUPON", "startsAt": "2026-10-15T00:00:00Z", "endsAt": "2099-12-31T16:59:59Z",
				 "benefit": {"type": "PERCENTAGE", "value": 1000, "maxDiscountAmount": 30000},
				 "scope": {"type": "ORDER", "targets": []},
				 "stacking": {"mode": "STACKABLE_WITH_SELECTED_GROUPS", "group": "ORDER_DISCOUNT",
				              "compatibleGroups": ["PRODUCT_DISCOUNT"]},
				 "eligibility": {"branchIds": ["%s"], "fulfillmentTypes": ["PICKUP"], "orderTypes": ["INDIVIDUAL", "GROUP"],
				                 "weekdays": [1, 2, 3, 4, 5], "timeWindows": [{"start": "07:00", "end": "11:00"}],
				                 "minEligibleSubtotal": 50000, "firstOrderOnly": true},
				 "limits": {"total": 1000, "perCustomer": 1, "daily": 100, "perBranch": null},
				 "cancellationUsagePolicy": "RESTORE_USAGE", "riskPolicy": "NONE"}
				""".formatted(code, branch));

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(created.getHeader("ETag")).isEqualTo("\"v0\"");
		String id = JsonPath.read(created.getContentAsString(), "$.promotionId");
		assertThat(created.getHeader("Location")).endsWith("/promotions/" + id);

		MockHttpServletResponse fetched = fetch(id);
		assertThat(fetched.getStatus()).as(fetched.getContentAsString()).isEqualTo(200);
		String body = fetched.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo(code);
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("DRAFT");
		assertThat(JsonPath.<String>read(body, "$.activationType")).isEqualTo("COUPON");
		assertThat(JsonPath.<String>read(body, "$.startsAt")).isEqualTo("2026-10-15T00:00:00Z");
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.benefit"))
			.containsEntry("type", "PERCENTAGE").containsEntry("value", 1000).containsEntry("maxDiscountAmount", 30000);
		assertThat(JsonPath.<String>read(body, "$.scope.type")).isEqualTo("ORDER");
		assertThat(JsonPath.<List<String>>read(body, "$.stacking.compatibleGroups")).containsExactly("PRODUCT_DISCOUNT");
		assertThat(JsonPath.<List<String>>read(body, "$.eligibility.branchIds")).containsExactly(branch);
		assertThat(JsonPath.<List<String>>read(body, "$.eligibility.orderTypes")).containsExactly("INDIVIDUAL", "GROUP");
		assertThat(JsonPath.<List<Integer>>read(body, "$.eligibility.weekdays")).containsExactly(1, 2, 3, 4, 5);
		assertThat(JsonPath.<String>read(body, "$.eligibility.timeWindows[0].start")).isEqualTo("07:00");
		assertThat(JsonPath.<String>read(body, "$.eligibility.timeWindows[0].end")).isEqualTo("11:00");
		assertThat(JsonPath.<Integer>read(body, "$.eligibility.minEligibleSubtotal")).isEqualTo(50000);
		assertThat(JsonPath.<Boolean>read(body, "$.eligibility.firstOrderOnly")).isTrue();
		assertThat(JsonPath.<Integer>read(body, "$.limits.perCustomer")).isEqualTo(1);
		assertThat(JsonPath.<Object>read(body, "$.limits.perBranch")).isNull();
		assertThat(JsonPath.<Integer>read(body, "$.usage.usedCount")).isZero();
		assertThat(JsonPath.<Boolean>read(body, "$.usage.lockedByUsage")).isFalse();
		assertThat(audits(id, "PROMOTION_CREATE")).isEqualTo(1);
		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM prm_promotion_branch WHERE promotion_id = ?")
			.param(bytes(id))
			.query(Long.class)
			.single()).isEqualTo(1);
	}

	@Test
	void aMinimalPayloadGetsTheDefaults() throws Exception {
		String body = fetch(id(create(promotion(code(), "FIXED_AMOUNT", 20000, null, null)))).getContentAsString();

		assertThat(JsonPath.<Integer>read(body, "$.priority")).isZero();
		assertThat(JsonPath.<Object>read(body, "$.startsAt")).isNull();
		assertThat(JsonPath.<List<String>>read(body, "$.eligibility.branchIds")).isEmpty();
		assertThat(JsonPath.<Boolean>read(body, "$.eligibility.firstOrderOnly")).isFalse();
		assertThat(JsonPath.<Object>read(body, "$.limits.total")).isNull();
		assertThat(JsonPath.<String>read(body, "$.cancellationUsagePolicy")).isEqualTo("RESTORE_USAGE");
		assertThat(JsonPath.<String>read(body, "$.riskPolicy")).isEqualTo("NONE");
	}

	@Test
	void aConfigTheEngineCannotRunIsRefusedWithEveryReason() throws Exception {
		assertInvalidConfig(create(promotion(code(), "FREE_DELIVERY", 0, null, null)), "benefit.type", "NOT_SUPPORTED");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 10001, null, null)), "benefit.value", "OUT_OF_RANGE");
		assertInvalidConfig(create(promotion(code(), "FIXED_AMOUNT", 0, null, null)), "benefit.value", "OUT_OF_RANGE");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, "2027-02-01T00:00:00Z",
				"2027-01-01T00:00:00Z")), "endsAt", "MUST_BE_AFTER_STARTS_AT");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, "2027-01-01T00:00:00Z",
				"2027-01-01T00:00:00Z")), "endsAt", "MUST_BE_AFTER_STARTS_AT");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("\"ORDER\"", "\"VARIANT\"")), "scope.type", "NOT_SUPPORTED");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("\"ORDER\"", "\"PRODUCT\"")), "scope.targets", "NOT_BLANK");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("{\"type\": \"ORDER\", \"targets\": []}",
					"{\"type\": \"PRODUCT\", \"targets\": [{\"type\": \"VARIANT\", \"id\": \"%s\"}]}"
						.formatted(UUID.randomUUID()))), "scope.targets", "NOT_SUPPORTED");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("\"targets\": []", "\"targets\": [{\"type\": \"PRODUCT\", \"id\": \"%s\"}]"
				.formatted(UUID.randomUUID()))), "scope.targets", "NOT_ALLOWED");
		assertInvalidConfig(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"limits\": {\"perBranch\": 5}")), "limits.perBranch", "NOT_SUPPORTED");
		assertInvalidConfig(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"riskPolicy\": \"REVIEW_REQUIRED\"")), "riskPolicy", "NOT_SUPPORTED");
		assertInvalidConfig(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"weekdays\": [0]}")), "eligibility.weekdays", "OUT_OF_RANGE");
		assertInvalidConfig(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"timeWindows\": [{\"start\": \"11:00\", \"end\": \"07:00\"}]}")),
				"eligibility.timeWindows[0].end", "MUST_BE_AFTER_START");

		MockHttpServletResponse both = create(promotion(code(), "FREE_DELIVERY", 0, "2027-02-01T00:00:00Z",
				"2027-01-01T00:00:00Z"));
		assertProblem(both, 422, "PROMOTION_INVALID_CONFIG");
		assertThat(JsonPath.<List<String>>read(both.getContentAsString(), "$.errors[*].field"))
			.containsExactlyInAnyOrder("benefit.type", "endsAt");
	}

	@Test
	void aProductOrCategoryScopeKeepsItsTargetsAndExclusions() throws Exception {
		UUID category = UUID.randomUUID();
		UUID product = UUID.randomUUID();
		String created = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("{\"type\": \"ORDER\", \"targets\": []}", """
					{"type": "CATEGORY", "targets": [{"type": "CATEGORY", "id": "%s"},
					 {"type": "PRODUCT", "id": "%s", "excluded": true}]}""".formatted(category, product))));

		String body = fetch(created).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.scope.type")).isEqualTo("CATEGORY");
		assertThat(JsonPath.<List<String>>read(body, "$.scope.targets[?(@.excluded == true)].id"))
			.containsExactly(product.toString());
		assertThat(JsonPath.<List<String>>read(body, "$.scope.targets[?(@.excluded == false)].id"))
			.containsExactly(category.toString());
	}

	@Test
	void aNullListOrListItemIsAValidationErrorOnCreateAndEdit() throws Exception {
		String base = promotion(code(), "PERCENTAGE", 1000, null, null);
		assertInvalid(create(base.replace("\"targets\": []", "\"targets\": null")), "scope.targets", "NOT_NULL");
		assertInvalid(create(base.replace("\"targets\": []", "\"targets\": [null]")), "scope.targets[0]", "NOT_NULL");
		assertInvalid(create(base.replace("\"group\": \"ORDER_DISCOUNT\"",
				"\"group\": \"ORDER_DISCOUNT\", \"compatibleGroups\": [null]")), "stacking.compatibleGroups[0]",
				"NOT_NULL");
		for (String list : List.of("branchIds", "fulfillmentTypes", "orderTypes", "weekdays", "timeWindows")) {
			assertInvalid(create(withExtra(base, "\"eligibility\": {\"%s\": [null]}".formatted(list))),
					"eligibility." + list + "[0]", "NOT_NULL");
		}

		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));
		assertInvalid(edit(id, "\"v0\"", "{\"eligibility\": {\"weekdays\": [1, null]}}"), "eligibility.weekdays[1]",
				"NOT_NULL");
		assertInvalid(edit(id, "\"v0\"", "{\"scope\": {\"type\": \"ORDER\", \"targets\": null}}"), "scope.targets",
				"NOT_NULL");
		assertInvalid(edit(id, "\"v0\"", "{\"stacking\": {\"mode\": \"EXCLUSIVE\", \"group\": \"ORDER_DISCOUNT\", "
				+ "\"compatibleGroups\": [null]}}"), "stacking.compatibleGroups[0]", "NOT_NULL");
	}

	@Test
	void anAmountIsAtMostOneBillionAndWeekdaysAreASet() throws Exception {
		assertInvalidConfig(create(promotion(code(), "FIXED_AMOUNT", Long.MAX_VALUE, null, null)), "benefit.value",
				"OUT_OF_RANGE");
		assertInvalidConfig(create(promotion(code(), "FIXED_AMOUNT", 1_000_000_001, null, null)), "benefit.value",
				"OUT_OF_RANGE");
		assertThat(create(promotion(code(), "FIXED_AMOUNT", 1_000_000_000, null, null)).getStatus()).isEqualTo(201);

		String id = id(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"weekdays\": [5, 1, 5, 1]}")));
		assertThat(JsonPath.<List<Integer>>read(fetch(id).getContentAsString(), "$.eligibility.weekdays"))
			.containsExactly(1, 5);
	}

	@Test
	void resumingAfterTheStartWasMovedLaterWaitsForTheStart() throws Exception {
		Instant later = this.clock.instant().plus(Duration.ofDays(2)).truncatedTo(ChronoUnit.SECONDS);
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));
		assertStatus(action(id, "schedule", "\"v0\""), "ACTIVE", "\"v1\"");
		assertStatus(action(id, "pause", "\"v1\""), "PAUSED", "\"v2\"");
		assertThat(edit(id, "\"v2\"", "{\"startsAt\": \"%s\"}".formatted(later)).getStatus()).isEqualTo(200);

		assertStatus(action(id, "resume", "\"v3\""), "SCHEDULED", "\"v4\"");
		assertThat(JsonPath.<String>read(fetch(id).getContentAsString(), "$.status")).isEqualTo("SCHEDULED");
		assertThat(list("status=ACTIVE")).doesNotContain(id);
		assertThat(list("status=SCHEDULED")).contains(id);
	}

	@Test
	void compatibleGroupsGoOnlyWithSelectedGroupStacking() throws Exception {
		String base = promotion(code(), "PERCENTAGE", 1000, null, null);
		assertInvalidConfig(create(base.replace("\"mode\": \"EXCLUSIVE\"",
				"\"mode\": \"STACKABLE_WITH_SELECTED_GROUPS\"")), "stacking.compatibleGroups", "NOT_BLANK");
		assertInvalidConfig(create(promotion(code(), "PERCENTAGE", 1000, null, null)
			.replace("\"group\": \"ORDER_DISCOUNT\"",
					"\"group\": \"ORDER_DISCOUNT\", \"compatibleGroups\": [\"PRODUCT_DISCOUNT\"]")),
				"stacking.compatibleGroups", "NOT_ALLOWED");
	}

	@Test
	void aCodeIsUniqueWithCaseIgnored() throws Exception {
		String code = code();
		id(create(promotion(code, "PERCENTAGE", 1000, null, null)));

		assertProblem(create(promotion(code, "PERCENTAGE", 500, null, null)), 409, "PROMOTION_CODE_TAKEN");
		assertProblem(create(promotion(code.toLowerCase(), "PERCENTAGE", 500, null, null)), 409,
				"PROMOTION_CODE_TAKEN");
		String other = id(create(promotion(code(), "PERCENTAGE", 500, null, null)));
		assertProblem(edit(other, "\"v0\"", "{\"code\": \"%s\"}".formatted(code)), 409, "PROMOTION_CODE_TAKEN");
	}

	@Test
	void unknownPromotionAndBranchAreRefused() throws Exception {
		assertProblem(fetch(UUID.randomUUID().toString()), 404, "PROMOTION_NOT_FOUND");
		assertProblem(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"branchIds\": [\"%s\"]}".formatted(UUID.randomUUID()))), 404, "BRANCH_NOT_FOUND");
		assertProblem(action(UUID.randomUUID().toString(), "schedule", "\"v0\""), 404, "PROMOTION_NOT_FOUND");
	}

	@Test
	void theSameIdempotencyKeyCreatesOnePromotion() throws Exception {
		String key = UUID.randomUUID().toString();
		String json = promotion(code(), "PERCENTAGE", 1000, null, null);

		String id = id(create(json, key));
		MockHttpServletResponse again = create(json, key);

		assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(201);
		assertThat(again.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(JsonPath.<String>read(again.getContentAsString(), "$.promotionId")).isEqualTo(id);
		assertThat(audits(id, "PROMOTION_CREATE")).isEqualTo(1);
	}

	@Test
	void theLifecycleMovesDraftToArchivedAndRefusesOtherMoves() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));

		assertTransitionRefused(action(id, "pause", "\"v0\""));
		assertTransitionRefused(action(id, "resume", "\"v0\""));
		assertProblem(action(id, "schedule", null), 428, "PRECONDITION_REQUIRED");
		assertProblem(action(id, "schedule", "\"v9\""), 412, "VERSION_CONFLICT");

		assertStatus(action(id, "schedule", "\"v0\""), "ACTIVE", "\"v1\"");
		assertTransitionRefused(action(id, "schedule", "\"v1\""));
		assertTransitionRefused(action(id, "resume", "\"v1\""));
		assertStatus(action(id, "pause", "\"v1\""), "PAUSED", "\"v2\"");
		assertStatus(action(id, "resume", "\"v2\""), "ACTIVE", "\"v3\"");
		assertStatus(action(id, "archive", "\"v3\""), "ARCHIVED", "\"v4\"");
		assertTransitionRefused(action(id, "archive", "\"v4\""));
		assertTransitionRefused(action(id, "resume", "\"v4\""));

		assertThat(auditValues(id, "PROMOTION_SCHEDULE", "old_value")).contains("DRAFT");
		assertThat(auditValues(id, "PROMOTION_SCHEDULE", "new_value")).contains("ACTIVE");
		assertThat(audits(id, "PROMOTION_PAUSE")).isEqualTo(1);
		assertThat(audits(id, "PROMOTION_RESUME")).isEqualTo(1);
		assertThat(auditValues(id, "PROMOTION_ARCHIVE", "new_value")).contains("ARCHIVED");
	}

	@Test
	void aFutureStartIsScheduledAndBecomesActiveWhenItComes() throws Exception {
		Instant now = this.clock.instant().truncatedTo(ChronoUnit.SECONDS);
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, now.plus(Duration.ofMinutes(5)).toString(),
				null)));

		assertStatus(action(id, "schedule", "\"v0\""), "SCHEDULED", "\"v1\"");
		assertTransitionRefused(action(id, "pause", "\"v1\""));
		assertThat(list("status=SCHEDULED")).contains(id);

		this.clock.advance(Duration.ofMinutes(6));

		assertThat(JsonPath.<String>read(fetch(id).getContentAsString(), "$.status")).isEqualTo("ACTIVE");
		assertThat(list("status=ACTIVE")).contains(id);
		assertThat(list("status=SCHEDULED")).doesNotContain(id);
		assertStatus(action(id, "pause", "\"v1\""), "PAUSED", "\"v2\"");
	}

	@Test
	void aPromotionPastItsEndIsExpiredAndCanOnlyBeArchived() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));
		assertStatus(action(id, "schedule", "\"v0\""), "ACTIVE", "\"v1\"");
		assertStatus(action(id, "pause", "\"v1\""), "PAUSED", "\"v2\"");
		endedAnHourAgo(id);

		assertThat(JsonPath.<String>read(fetch(id).getContentAsString(), "$.status")).isEqualTo("EXPIRED");
		assertThat(list("status=EXPIRED")).contains(id);
		assertThat(list("status=PAUSED")).doesNotContain(id);
		assertTransitionRefused(action(id, "resume", "\"v2\""));
		assertTransitionRefused(edit(id, "\"v2\"", "{\"name\": \"Đổi tên\"}"));
		assertStatus(action(id, "archive", "\"v2\""), "ARCHIVED", "\"v3\"");
	}

	@Test
	void aDraftWhoseWindowHasEndedCannotBeScheduled() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, "2020-01-01T00:00:00Z", "2020-02-01T00:00:00Z")));

		assertInvalidConfig(action(id, "schedule", "\"v0\""), "endsAt", "ALREADY_ENDED");
		assertThat(JsonPath.<String>read(fetch(id).getContentAsString(), "$.status")).isEqualTo("DRAFT");
	}

	@Test
	void anEditReplacesWhatWasSentAndAuditsTheChangedFields() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));

		MockHttpServletResponse edited = edit(id, "\"v0\"", """
				{"name": "Giảm 15%", "benefit": {"type": "PERCENTAGE", "value": 1500, "maxDiscountAmount": 20000},
				 "limits": {"total": 50}, "description": "mô tả"}
				""");

		assertThat(edited.getStatus()).as(edited.getContentAsString()).isEqualTo(200);
		assertThat(edited.getHeader("ETag")).isEqualTo("\"v1\"");
		String body = edited.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.name")).isEqualTo("Giảm 15%");
		assertThat(JsonPath.<Integer>read(body, "$.benefit.value")).isEqualTo(1500);
		assertThat(JsonPath.<Integer>read(body, "$.limits.total")).isEqualTo(50);
		assertThat(JsonPath.<String>read(body, "$.stacking.mode")).isEqualTo("EXCLUSIVE");
		String before = auditValues(id, "PROMOTION_UPDATE", "old_value");
		assertThat(before).contains("name", "benefit", "limits", "description").doesNotContain("stacking");
		assertThat(auditValues(id, "PROMOTION_UPDATE", "new_value")).contains("1500", "Giảm 15%");

		assertThat(edit(id, "\"v1\"", "{\"name\": \"Giảm 15%\"}").getHeader("ETag")).as("no change")
			.isEqualTo("\"v1\"");
		assertThat(audits(id, "PROMOTION_UPDATE")).isEqualTo(1);
		assertProblem(edit(id, "\"v0\"", "{\"name\": \"x\"}"), 412, "VERSION_CONFLICT");
		assertProblem(edit(id, null, "{\"name\": \"x\"}"), 428, "PRECONDITION_REQUIRED");
	}

	@Test
	void anEditFollowsTheRulesOfCreate() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));

		assertInvalidConfig(edit(id, "\"v0\"", "{\"benefit\": {\"type\": \"PERCENTAGE\", \"value\": 20000}}"),
				"benefit.value", "OUT_OF_RANGE");
		assertInvalidConfig(edit(id, "\"v0\"", "{\"scope\": {\"type\": \"COLLECTION\"}}"), "scope.type",
				"NOT_SUPPORTED");
		assertInvalid(edit(id, "\"v0\"", "{\"status\": \"ACTIVE\"}"), "status", "NOT_ALLOWED");
		assertInvalid(edit(id, "\"v0\"", "{\"benefit\": null}"), "benefit", "NOT_BLANK");
		assertInvalid(edit(id, "\"v0\"", "{\"benefit\": {\"type\": \"FREE_ITEM\", \"value\": 1}}"), "benefit",
				"INVALID_TYPE");
		assertInvalid(edit(id, "\"v0\"", "{\"benefit\": {\"type\": \"PERCENTAGE\"}}"), "benefit.value", "NOT_NULL");
		assertInvalid(edit(id, "\"v0\"", "{\"eligibility\": {\"timeWindows\": [{\"start\": \"7h\", \"end\": \"11:00\"}]}}"),
				"eligibility.timeWindows[0].start", "PATTERN");
		assertInvalid(edit(id, "\"v0\"", "{\"name\": \"  \"}"), "name", "NOT_BLANK");
		assertProblem(edit(UUID.randomUUID().toString(), "\"v0\"", "{\"name\": \"x\"}"), 404, "PROMOTION_NOT_FOUND");
	}

	@Test
	void onlyADraftScheduledOrPausedPromotionIsEdited() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));
		assertStatus(action(id, "schedule", "\"v0\""), "ACTIVE", "\"v1\"");

		assertTransitionRefused(edit(id, "\"v1\"", "{\"name\": \"Đang chạy\"}"));

		assertStatus(action(id, "pause", "\"v1\""), "PAUSED", "\"v2\"");
		assertThat(edit(id, "\"v2\"", "{\"name\": \"Tạm dừng\"}").getStatus()).isEqualTo(200);
		assertInvalidConfig(edit(id, "\"v3\"", "{\"endsAt\": \"2020-01-01T00:00:00Z\"}"), "endsAt", "ALREADY_ENDED");
	}

	@Test
	void aUsedPromotionOnlyChangesWhatDoesNotChangeAPrice() throws Exception {
		Instant endsAt = this.clock.instant().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, endsAt.toString())));
		consumedOnce(id);

		assertThat(JsonPath.<Boolean>read(fetch(id).getContentAsString(), "$.usage.lockedByUsage")).isTrue();
		assertThat(JsonPath.<Integer>read(fetch(id).getContentAsString(), "$.usage.usedCount")).isEqualTo(1);
		assertLocked(edit(id, "\"v0\"", "{\"benefit\": {\"type\": \"PERCENTAGE\", \"value\": 2000}}"));
		assertLocked(edit(id, "\"v0\"", "{\"endsAt\": \"%s\"}".formatted(endsAt.minus(Duration.ofDays(1)))));
		assertLocked(edit(id, "\"v0\"", "{\"endsAt\": null}"));
		assertLocked(edit(id, "\"v0\"", "{\"name\": \"Tên mới\", \"limits\": {\"total\": 5}}"));

		MockHttpServletResponse edited = edit(id, "\"v0\"", """
				{"name": "Tên mới", "description": "mô tả mới", "endsAt": "%s"}
				""".formatted(endsAt.plus(Duration.ofDays(1))));
		assertThat(edited.getStatus()).as(edited.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(edited.getContentAsString(), "$.name")).isEqualTo("Tên mới");
	}

	@Test
	void theEtagOfCreateAndEditIsTheStoredVersionAlsoWithBranches() throws Exception {
		String branch = branch();
		MockHttpServletResponse created = create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"branchIds\": [\"%s\"]}".formatted(branch)));
		String id = id(created);
		assertThat(created.getHeader("ETag")).isEqualTo("\"v0\"");
		assertThat(fetch(id).getHeader("ETag")).isEqualTo("\"v0\"");

		MockHttpServletResponse edited = edit(id, "\"v0\"",
				"{\"eligibility\": {\"branchIds\": [\"%s\", \"%s\"]}}".formatted(branch, branch()));
		assertThat(edited.getStatus()).as(edited.getContentAsString()).isEqualTo(200);
		assertThat(edited.getHeader("ETag")).isEqualTo("\"v1\"");
		assertThat(fetch(id).getHeader("ETag")).isEqualTo("\"v1\"");

		assertProblem(action(id, "schedule", "\"v0\""), 412, "VERSION_CONFLICT");
		assertStatus(action(id, "schedule", edited.getHeader("ETag")), "ACTIVE", "\"v2\"");
		assertThat(fetch(id).getHeader("ETag")).isEqualTo("\"v2\"");
	}

	@Test
	void theListFiltersByStatusActivationBranchAndActiveAt() throws Exception {
		String branch = branch();
		Instant now = this.clock.instant().truncatedTo(ChronoUnit.SECONDS);
		String draft = id(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"branchIds\": [\"%s\"]}".formatted(branch))));
		// DELIVERY only: a running AUTOMATIC Promotion for PICKUP would price other tests' checkouts.
		String automatic = id(create(withExtra(promotion(code(), "FIXED_AMOUNT", 10000, null, null)
			.replace("\"COUPON\"", "\"AUTOMATIC\""), "\"eligibility\": {\"fulfillmentTypes\": [\"DELIVERY\"]}")));
		String elsewhere = id(create(withExtra(promotion(code(), "PERCENTAGE", 1000, null, null),
				"\"eligibility\": {\"branchIds\": [\"%s\"]}".formatted(branch()))));
		String nextWeek = id(create(promotion(code(), "PERCENTAGE", 1000, now.plus(Duration.ofDays(7)).toString(),
				now.plus(Duration.ofDays(14)).toString())));
		assertStatus(action(nextWeek, "schedule", "\"v0\""), "SCHEDULED", "\"v1\"");
		assertStatus(action(automatic, "schedule", "\"v0\""), "ACTIVE", "\"v1\"");

		assertThat(list("status=DRAFT")).contains(draft, elsewhere).doesNotContain(automatic, nextWeek);
		assertThat(list("activationType=AUTOMATIC")).contains(automatic).doesNotContain(draft, nextWeek);
		assertThat(list("branchId=" + branch)).contains(draft, automatic, nextWeek).doesNotContain(elsewhere);
		assertThat(list("activeAt=" + now.plus(Duration.ofDays(8)))).contains(automatic, nextWeek)
			.doesNotContain(draft);
		assertThat(list("activeAt=" + now.plus(Duration.ofDays(15)))).contains(automatic).doesNotContain(nextWeek);
		List<String> newestFirst = list("size=100");
		assertThat(newestFirst.indexOf(nextWeek)).isLessThan(newestFirst.indexOf(draft));
	}

	@Test
	void staffReadPromotionsAndOnlyManagersOfTheStoreChangeThem() throws Exception {
		String id = id(create(promotion(code(), "PERCENTAGE", 1000, null, null)));
		UUID branch = UUID.fromString(branch());
		Session staff = staffWith(branch, "STAFF");
		Session barista = staffWith(branch, "BARISTA");
		Session manager = staffWith(branch, "MANAGER");

		assertThat(this.auth.perform(get(PROMOTIONS + "/" + id), staff, false).getStatus()).isEqualTo(200);
		assertThat(this.auth.perform(get(PROMOTIONS), manager, false).getStatus()).isEqualTo(200);
		assertProblem(this.auth.perform(get(PROMOTIONS), barista, false), 403, "PERMISSION_DENIED");
		assertProblem(this.auth.perform(post(PROMOTIONS).contentType(MediaType.APPLICATION_JSON)
			.content(promotion(code(), "PERCENTAGE", 1000, null, null)), manager, true), 403, "PERMISSION_DENIED");
		assertProblem(this.auth.perform(post(PROMOTIONS + "/" + id + "/schedule").header("If-Match", "\"v0\""), staff,
				true), 403, "PERMISSION_DENIED");
	}

	private Session staffWith(UUID branch, String role) {
		UUID user = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(user, branch, role);
		return this.fixtures.openSession(user);
	}

	private void consumedOnce(String id) {
		this.jdbc.sql("""
				INSERT INTO prm_promotion_usage (id, promotion_id, order_id, customer_id, branch_id, usage_action,
				                                 discount_amount, occurred_at)
				VALUES (?, ?, ?, ?, ?, 'CONSUME', 5000, UTC_TIMESTAMP(6))
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), bytes(id), UuidBinary.toBytes(UUID.randomUUID()),
					UuidBinary.toBytes(UUID.randomUUID()), UuidBinary.toBytes(UUID.randomUUID()))
			.update();
	}

	private void endedAnHourAgo(String id) {
		this.jdbc.sql("UPDATE prm_promotion SET starts_at = NULL, ends_at = ? WHERE id = ?")
			.params(this.clock.instant().minus(Duration.ofHours(1)), bytes(id))
			.update();
	}

	private static String code() {
		return "T" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();
	}

	private static String promotion(String code, String benefitType, long value, String startsAt, String endsAt) {
		return """
				{"code": "%s", "name": "Khuyến mãi test", "activationType": "COUPON", "startsAt": %s, "endsAt": %s,
				 "benefit": {"type": "%s", "value": %d}, "scope": {"type": "ORDER", "targets": []},
				 "stacking": {"mode": "EXCLUSIVE", "group": "ORDER_DISCOUNT"}}
				""".formatted(code, quoted(startsAt), quoted(endsAt), benefitType, value);
	}

	private static String withExtra(String json, String extra) {
		int end = json.lastIndexOf('}');
		return json.substring(0, end) + ", " + extra + "}";
	}

	private static String quoted(String value) {
		return (value != null) ? "\"" + value + "\"" : "null";
	}

	private MockHttpServletResponse create(String json) throws Exception {
		return create(json, null);
	}

	private MockHttpServletResponse create(String json, String idempotencyKey) throws Exception {
		var request = post(PROMOTIONS).contentType(MediaType.APPLICATION_JSON).content(json);
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private MockHttpServletResponse fetch(String id) throws Exception {
		return this.auth.perform(get(PROMOTIONS + "/" + id), this.admin, false);
	}

	private MockHttpServletResponse edit(String id, String ifMatch, String json) throws Exception {
		var request = patch(PROMOTIONS + "/" + id).contentType("application/merge-patch+json").content(json);
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private MockHttpServletResponse action(String id, String action, String ifMatch) throws Exception {
		var request = post(PROMOTIONS + "/" + id + "/" + action);
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private List<String> list(String query) throws Exception {
		MockHttpServletResponse listed = this.auth.perform(get(PROMOTIONS + "?size=100&" + query), this.admin, false);
		assertThat(listed.getStatus()).as(listed.getContentAsString()).isEqualTo(200);
		return JsonPath.read(listed.getContentAsString(), "$.items[*].promotionId");
	}

	private static String id(MockHttpServletResponse created) throws Exception {
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.promotionId");
	}

	private static void assertStatus(MockHttpServletResponse response, String status, String etag) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.status")).isEqualTo(status);
		assertThat(response.getHeader("ETag")).isEqualTo(etag);
	}

	private static void assertTransitionRefused(MockHttpServletResponse response) throws Exception {
		assertProblem(response, 409, "PROMOTION_INVALID_TRANSITION");
	}

	private static void assertLocked(MockHttpServletResponse response) throws Exception {
		assertProblem(response, 409, "PROMOTION_LOCKED_BY_USAGE");
	}

	private static void assertInvalidConfig(MockHttpServletResponse response, String field, String code)
			throws Exception {
		assertProblem(response, 422, "PROMOTION_INVALID_CONFIG");
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].field")).isEqualTo(field);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].code")).isEqualTo(code);
	}

	private static void assertInvalid(MockHttpServletResponse response, String field, String code) throws Exception {
		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].field")).isEqualTo(field);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].code")).isEqualTo(code);
	}

	private String auditValues(String id, String action, String column) {
		return this.jdbc
			.sql("SELECT CAST(" + column + " AS CHAR) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.params(bytes(id), action)
			.query(String.class)
			.single();
	}

	private long audits(String id, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.params(bytes(id), action)
			.query(Long.class)
			.single();
	}

	private static byte[] bytes(String id) {
		return UuidBinary.toBytes(UUID.fromString(id));
	}

	private String branch() throws Exception {
		MockHttpServletResponse created = this.auth.perform(post(BACKOFFICE + "/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi Khuyến mãi", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(("P-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase())), this.admin,
				true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}

package vn.hayi.shop.promotion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
import vn.hayi.shop.StatementCounterConfiguration;
import vn.hayi.shop.StatementCounterConfiguration.StatementCounter;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeGenerator;

/** Admins add coupon codes to a COUPON Promotion, typed in or generated, and disable them (API 11 §1). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class,
		StatementCounterConfiguration.class })
class BackofficeCouponCodeTest {

	static final String PROMOTIONS = "/api/backoffice/v1/promotions";

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	StatementCounter statements;

	BackofficeAuth auth;

	Session admin;

	@BeforeEach
	void setUp() throws Exception {
		this.clock.reset();
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
	}

	@Test
	void typedCodesAreStoredInUpperCaseAndListedOldestFirst() throws Exception {
		String promotion = couponPromotion();
		String first = unique("hy");
		String second = unique("hy");
		MockHttpServletResponse added = add(promotion, "{\"codes\": [\"%s\", \"%s\"]}".formatted(first, second));

		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<List<String>>read(added.getContentAsString(), "$.items[*].code"))
			.containsExactly(first.toUpperCase(), second.toUpperCase());
		assertThat(JsonPath.<List<String>>read(added.getContentAsString(), "$.items[*].status"))
			.containsExactly("ACTIVE", "ACTIVE");
		MockHttpServletResponse listed = list(promotion, "");
		assertThat(JsonPath.<List<String>>read(listed.getContentAsString(), "$.items[*].code"))
			.containsExactly(first.toUpperCase(), second.toUpperCase());
		assertThat(JsonPath.<Integer>read(listed.getContentAsString(), "$.page.totalItems")).isEqualTo(2);
		assertThat(audits(promotion, "COUPON_CODES_CREATE")).isEqualTo(1);
	}

	@Test
	void aCodeIsUniqueAcrossPromotionsWithCaseIgnored() throws Exception {
		String taken = unique("dup");
		assertThat(add(couponPromotion(), "{\"codes\": [\"%s\"]}".formatted(taken)).getStatus()).isEqualTo(201);

		String other = couponPromotion();
		String fresh = unique("ok");
		MockHttpServletResponse refused = add(other,
				"{\"codes\": [\"%s\", \"%s\"]}".formatted(fresh, taken.toLowerCase()));

		assertProblem(refused, 409, "COUPON_CODE_TAKEN");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].field")).isEqualTo("codes[1]");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].code")).isEqualTo("TAKEN");
		// Nothing of the request is added.
		assertThat(JsonPath.<Integer>read(list(other, "").getContentAsString(), "$.page.totalItems")).isZero();
	}

	@Test
	void concurrentRequestsWithSharedCodesInOppositeOrderGiveOneSuccessAndOneConflict() throws Exception {
		for (int round = 0; round < 3; round++) {
			String first = couponPromotion();
			String second = couponPromotion();
			// `_` and `-` sort apart in Java and in the unique key: mixed in, they show the insert order is the key's.
			List<String> codes = IntStream.range(0, 300).mapToObj(BackofficeCouponCodeTest::withPunctuation).toList();
			List<String> reversed = new ArrayList<>(codes);
			Collections.reverse(reversed);

			CountDownLatch start = new CountDownLatch(1);
			try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
				Future<MockHttpServletResponse> a = pool.submit(() -> {
					start.await();
					return add(first, codesJson(codes));
				});
				Future<MockHttpServletResponse> b = pool.submit(() -> {
					start.await();
					return add(second, codesJson(reversed));
				});
				start.countDown();
				List<MockHttpServletResponse> answers = List.of(a.get(), b.get());

				assertThat(answers).extracting(MockHttpServletResponse::getStatus)
					.as(answers.get(0).getContentAsString() + " / " + answers.get(1).getContentAsString())
					.containsExactlyInAnyOrder(201, 409);
				MockHttpServletResponse refused = answers.stream().filter(r -> r.getStatus() == 409).findFirst()
					.orElseThrow();
				// The loser tried again and saw every code of the winner: each one is named.
				assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.code")).isEqualTo("COUPON_CODE_TAKEN");
				assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.errors[*].code")).hasSize(300)
					.containsOnly("TAKEN");
			}
			long stored = this.jdbc.sql("SELECT COUNT(*) FROM prm_coupon_code WHERE promotion_id IN (?, ?)")
				.params(UuidBinary.toBytes(UUID.fromString(first)), UuidBinary.toBytes(UUID.fromString(second)))
				.query(Long.class)
				.single();
			assertThat(stored).isEqualTo(300);
		}
	}

	private static String codesJson(List<String> codes) {
		return "{\"codes\": [" + codes.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", ")) + "]}";
	}

	@Test
	void searchMatchesTheStartOfTheCodeWithCaseIgnoredAndCombinesWithStatus() throws Exception {
		String promotion = couponPromotion();
		String stem = unique("Q").toUpperCase();
		add(promotion, "{\"codes\": [\"%sA1\", \"%sA2\", \"%sB1\", \"X%s\"]}".formatted(stem, stem, stem, stem));
		String disabled = JsonPath.<List<String>>read(list(promotion, "q=" + stem + "A2").getContentAsString(),
				"$.items[*].codeId").getFirst();
		disable(promotion, disabled);

		assertThat(codes(list(promotion, "q= " + stem.toLowerCase() + "a "))).containsExactly(stem + "A1",
				stem + "A2");
		MockHttpServletResponse active = list(promotion, "q=" + stem + "&status=ACTIVE");
		assertThat(codes(active)).containsExactly(stem + "A1", stem + "B1");
		assertThat(JsonPath.<Integer>read(active.getContentAsString(), "$.page.totalItems")).isEqualTo(2);
		// Paging follows the filter: one per page gives two pages.
		MockHttpServletResponse paged = this.auth.perform(
				get(PROMOTIONS + "/" + promotion + "/coupon-codes?size=1&page=1&status=ACTIVE&q=" + stem), this.admin,
				false);
		assertThat(codes(paged)).containsExactly(stem + "B1");
		assertThat(JsonPath.<Integer>read(paged.getContentAsString(), "$.page.totalPages")).isEqualTo(2);
		// Not a substring search, and an empty q does not filter.
		assertThat(codes(list(promotion, "q=" + stem.substring(1)))).isEmpty();
		assertThat(JsonPath.<Integer>read(list(promotion, "q= ").getContentAsString(), "$.page.totalItems"))
			.isEqualTo(4);
	}

	@Test
	void likeWildcardsInTheSearchMatchLiterallyAndAnOverLongSearchIsRefused() throws Exception {
		String promotion = couponPromotion();
		String stem = unique("W").toUpperCase();
		add(promotion, "{\"codes\": [\"%s_1\", \"%sX1\"]}".formatted(stem, stem));

		assertThat(codes(list(promotion, "q=" + stem + "_"))).containsExactly(stem + "_1");
		assertThat(codes(list(promotion, "q=" + stem + "%"))).isEmpty();
		assertProblem(list(promotion, "q=" + "A".repeat(65)), 400, "VALIDATION_FAILED");
	}

	private static List<String> codes(MockHttpServletResponse listed) throws Exception {
		assertThat(listed.getStatus()).as(listed.getContentAsString()).isEqualTo(200);
		return JsonPath.read(listed.getContentAsString(), "$.items[*].code");
	}

	@Test
	void theSameCodeTwiceInOneRequestIsAValidationError() throws Exception {
		String code = unique("twice");
		MockHttpServletResponse refused = add(couponPromotion(),
				"{\"codes\": [\"%s\", \"%s\"]}".formatted(code, code.toLowerCase()));

		assertInvalid(refused, "codes[1]", "DUPLICATE");
	}

	@Test
	void exactlyOneOfCodesAndGenerateIsSent() throws Exception {
		String promotion = couponPromotion();

		assertProblem(add(promotion, "{}"), 400, "VALIDATION_FAILED");
		assertProblem(add(promotion, "{\"codes\": [\"%s\"], \"generate\": {\"count\": 1, \"length\": 8}}"
			.formatted(unique("both"))), 400, "VALIDATION_FAILED");
		assertInvalid(add(promotion, "{\"codes\": [null]}"), "codes[0]", "NOT_NULL");
		assertProblem(add(promotion, "{\"codes\": [\"a b\"]}"), 400, "VALIDATION_FAILED");
		assertProblem(add(promotion, "{\"generate\": {\"count\": 1, \"length\": 5}}"), 400, "VALIDATION_FAILED");
	}

	/** BE #275: a new code is persisted, not merged, so adding codes makes no SELECT per code. */
	@Test
	void addingOrGeneratingCodesMakesNoSelectPerCode() throws Exception {
		String promotion = couponPromotion();
		StringBuilder typed = new StringBuilder();
		String prefix = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		for (int i = 0; i < 50; i++) {
			typed.append((i == 0) ? "" : ", ").append('"').append(prefix).append(i).append('"');
		}

		this.statements.reset();
		MockHttpServletResponse generated = add(promotion,
				"{\"generate\": {\"count\": 200, \"prefix\": \"Q\", \"length\": 8}}");
		int forGenerated = this.statements.selects();
		this.statements.reset();
		MockHttpServletResponse added = add(promotion, "{\"codes\": [%s]}".formatted(typed));
		int forTyped = this.statements.selects();

		assertThat(generated.getStatus()).as(generated.getContentAsString()).isEqualTo(201);
		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(201);
		assertThat(forGenerated).as("SELECTs for 200 generated codes").isLessThan(30);
		assertThat(forTyped).as("SELECTs for 50 typed codes").isLessThan(30);
	}

	@Test
	void generateCreatesExactlyCountDistinctCodesWithoutLookAlikes() throws Exception {
		String promotion = couponPromotion();
		MockHttpServletResponse added = add(promotion,
				"{\"generate\": {\"count\": 300, \"prefix\": \"hy\", \"length\": 6}}");

		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(201);
		List<String> codes = JsonPath.read(added.getContentAsString(), "$.items[*].code");
		assertThat(codes).hasSize(300).doesNotHaveDuplicates().allSatisfy(code -> {
			assertThat(code).startsWith("HY").hasSize(8);
			assertThat(code.substring(2).chars()).allMatch(c -> CouponCodeGenerator.ALPHABET.indexOf(c) >= 0);
			assertThat(code).doesNotContain("0", "O", "1", "I", "L");
		});
		assertThat(JsonPath.<Integer>read(list(promotion, "").getContentAsString(), "$.page.totalItems"))
			.isEqualTo(300);
	}

	@Test
	void repeatingAGenerateWithTheSameIdempotencyKeyAddsNoCodes() throws Exception {
		String promotion = couponPromotion();
		String key = UUID.randomUUID().toString();
		String body = "{\"generate\": {\"count\": 5, \"length\": 8}}";

		MockHttpServletResponse first = add(promotion, body, key);
		MockHttpServletResponse repeat = add(promotion, body, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(201);
		assertThat(repeat.getStatus()).isEqualTo(201);
		assertThat(repeat.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(JsonPath.<List<String>>read(repeat.getContentAsString(), "$.items[*].code"))
			.isEqualTo(JsonPath.<List<String>>read(first.getContentAsString(), "$.items[*].code"));
		assertThat(JsonPath.<Integer>read(list(promotion, "").getContentAsString(), "$.page.totalItems"))
			.isEqualTo(5);
		// The same key on another Promotion is another request.
		assertProblem(add(couponPromotion(), body, key), 409, "IDEMPOTENCY_KEY_REUSED");
	}

	@Test
	void disablingIsIdempotentAndAuditedOnce() throws Exception {
		String promotion = couponPromotion();
		String codeId = JsonPath.read(
				add(promotion, "{\"codes\": [\"%s\"]}".formatted(unique("off"))).getContentAsString(),
				"$.items[0].codeId");

		MockHttpServletResponse disabled = disable(promotion, codeId);
		MockHttpServletResponse again = disable(promotion, codeId);

		assertThat(disabled.getStatus()).as(disabled.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(disabled.getContentAsString(), "$.status")).isEqualTo("DISABLED");
		assertThat(again.getStatus()).isEqualTo(200);
		assertThat(JsonPath.<String>read(again.getContentAsString(), "$.status")).isEqualTo("DISABLED");
		assertThat(audits(codeId, "COUPON_CODE_DISABLE")).isEqualTo(1);
		assertThat(JsonPath.<List<String>>read(list(promotion, "status=ACTIVE").getContentAsString(),
				"$.items[*].codeId")).doesNotContain(codeId);
		assertThat(JsonPath.<List<String>>read(list(promotion, "status=DISABLED").getContentAsString(),
				"$.items[*].codeId")).containsExactly(codeId);
	}

	@Test
	void aCodeOfAnotherPromotionIsNotFound() throws Exception {
		String codeId = JsonPath.read(
				add(couponPromotion(), "{\"codes\": [\"%s\"]}".formatted(unique("mine"))).getContentAsString(),
				"$.items[0].codeId");

		assertProblem(disable(couponPromotion(), codeId), 404, "PROMOTION_NOT_FOUND");
		assertProblem(disable(couponPromotion(), UUID.randomUUID().toString()), 404, "PROMOTION_NOT_FOUND");
		assertProblem(list(UUID.randomUUID().toString(), ""), 404, "PROMOTION_NOT_FOUND");
	}

	@Test
	void onlyACouponPromotionThatIsNotArchivedTakesCodes() throws Exception {
		String automatic = promotion("AUTOMATIC");
		MockHttpServletResponse refused = add(automatic, "{\"codes\": [\"%s\"]}".formatted(unique("auto")));
		assertProblem(refused, 422, "PROMOTION_INVALID_CONFIG");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].field"))
			.isEqualTo("activationType");

		String archived = couponPromotion();
		MockHttpServletResponse archive = this.auth
			.perform(post(PROMOTIONS + "/" + archived + "/archive").header("If-Match", "\"v0\""), this.admin, true);
		assertThat(archive.getStatus()).as(archive.getContentAsString()).isEqualTo(200);
		assertProblem(add(archived, "{\"codes\": [\"%s\"]}".formatted(unique("late"))), 409,
				"PROMOTION_INVALID_TRANSITION");
	}

	@Test
	void viewingNeedsPromotionViewAndChangingNeedsPromotionManage() throws Exception {
		String promotion = couponPromotion();
		// Staff of no Branch hold no permission.
		Session cashier = this.fixtures.openSession(this.fixtures.branchStaff());

		assertProblem(this.auth.perform(get(PROMOTIONS + "/" + promotion + "/coupon-codes"), cashier, false), 403,
				"PERMISSION_DENIED");
		assertProblem(this.auth.perform(post(PROMOTIONS + "/" + promotion + "/coupon-codes")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"codes\": [\"%s\"]}".formatted(unique("no"))), cashier, true), 403, "PERMISSION_DENIED");
	}

	private String couponPromotion() throws Exception {
		return promotion("COUPON");
	}

	private String promotion(String activationType) throws Exception {
		MockHttpServletResponse created = this.auth.perform(post(PROMOTIONS).contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"code": "%s", "name": "Coupon test", "activationType": "%s",
					 "benefit": {"type": "PERCENTAGE", "value": 1000}, "scope": {"type": "ORDER", "targets": []},
					 "stacking": {"mode": "EXCLUSIVE", "group": "ORDER_DISCOUNT"}}
					""".formatted(unique("P"), activationType)), this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.promotionId");
	}

	/**
	 * A unique code whose second character is {@code _}, {@code -}, a digit or a letter in turn: where codes first
	 * differ, Java's String order ({@code - 0 A _}) and the unique key's ({@code _ - 0 A}) disagree.
	 */
	private static String withPunctuation(int i) {
		return "R" + "_-0A".charAt(i % 4) + unique("").toUpperCase(Locale.ROOT);
	}

	/** BE #275: batches are inserted in {@link CouponCode#INDEX_ORDER}, which must be the order of the unique key. */
	@Test
	void theInsertOrderIsTheOrderOfTheUniqueKey() {
		String collation = this.jdbc
			.sql("SELECT collation_name FROM information_schema.columns WHERE table_schema = DATABASE()"
					+ " AND table_name = 'prm_coupon_code' AND column_name = 'code'")
			.query(String.class)
			.single();
		List<String> samples = new ArrayList<>(List.of("_", "-", "0", "9", "A", "Z", "__", "_-", "-_", "--", "A_", "A-",
				"A0", "AA", "AB_", "AB-9", "AB-A", "AB9", "ABA", "Z_Z", "Z-Z", "9_", "9-", "90", "9A", "X1_2", "X1-2",
				"X12", "X1A"));
		Random random = new Random(275);
		String alphabet = "_-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
		for (int i = 0; i < 300; i++) {
			StringBuilder code = new StringBuilder();
			for (int n = 1 + random.nextInt(8); n > 0; n--) {
				code.append(alphabet.charAt(random.nextInt(alphabet.length())));
			}
			samples.add(code.toString());
		}
		List<String> distinct = samples.stream().distinct().toList();
		String union = distinct.stream().map(code -> "SELECT ? AS c").collect(Collectors.joining(" UNION ALL "));
		List<String> byMysql = this.jdbc
			.sql("SELECT c FROM (" + union + ") t ORDER BY CONVERT(c USING utf8mb4) COLLATE " + collation)
			.params(distinct.toArray())
			.query(String.class)
			.list();

		assertThat(distinct.stream().sorted(CouponCode.INDEX_ORDER).toList()).as(collation).isEqualTo(byMysql);
	}

	private static String unique(String prefix) {
		return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
	}

	private MockHttpServletResponse add(String promotion, String json) throws Exception {
		return add(promotion, json, null);
	}

	private MockHttpServletResponse add(String promotion, String json, String idempotencyKey) throws Exception {
		var request = post(PROMOTIONS + "/" + promotion + "/coupon-codes").contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private MockHttpServletResponse list(String promotion, String query) throws Exception {
		return this.auth.perform(get(PROMOTIONS + "/" + promotion + "/coupon-codes?size=100&" + query), this.admin,
				false);
	}

	private MockHttpServletResponse disable(String promotion, String codeId) throws Exception {
		return this.auth.perform(post(PROMOTIONS + "/" + promotion + "/coupon-codes/" + codeId + "/disable"),
				this.admin, true);
	}

	private long audits(String entityId, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.params(UuidBinary.toBytes(UUID.fromString(entityId)), action)
			.query(Long.class)
			.single();
	}

	private static void assertInvalid(MockHttpServletResponse response, String field, String code) throws Exception {
		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].field")).isEqualTo(field);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].code")).isEqualTo(code);
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}

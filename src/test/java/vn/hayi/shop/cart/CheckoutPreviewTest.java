package vn.hayi.shop.cart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.Availability;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.Issue;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.IssueCode;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedLine;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedSelections;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.SelectionRequest;
import vn.hayi.shop.fulfillment.api.PickupSlot;
import vn.hayi.shop.fulfillment.api.PickupSlots;
import vn.hayi.shop.fulfillment.api.SlotCalendar;
import vn.hayi.shop.fulfillment.api.SlotDay;
import vn.hayi.shop.fulfillment.api.SlotQuery;
import vn.hayi.shop.fulfillment.api.SlotStatus;
import vn.hayi.shop.payment.PaymentConfigFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeRepository;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Eligibility;
import vn.hayi.shop.promotion.domain.PromotionConfig.Limits;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionConfig.TargetType;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Checkout preview of a PICKUP order from the server Cart (API 03 §2, Cart & Pricing §6.4–§6.7, Decision AZ). The
 * Catalog resolver and the slot calendar are fakes behind their {@code api} ports; their own behaviour is tested in
 * their modules.
 */
// Promotions in checkout are on here; they stay off elsewhere until Create Order takes them (BE #262).
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, CheckoutPreviewTest.FakeSlotsConfiguration.class,
		MutableClockConfiguration.class, IdentityFixtures.class })
class CheckoutPreviewTest {

	private static final AtomicInteger NEXT = new AtomicInteger();

	private static final LocalDate DAY = LocalDate.now(BranchTime.DEFAULT_ZONE).plusDays(1);

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	PromotionRepository promotions;

	@Autowired
	CouponCodeRepository couponCodes;

	@MockitoBean
	CatalogSelectionResolver resolver;

	@Autowired
	FakeSlots slots;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	/**
	 * The slot calendar for this test, in front of the real resolver (which other Fulfillment beans need as itself).
	 */
	@TestConfiguration
	static class FakeSlotsConfiguration {

		@Bean
		@Primary
		FakeSlots fakeSlots() {
			return new FakeSlots();
		}

	}

	static final class FakeSlots implements PickupSlots {

		volatile Function<SlotQuery, SlotCalendar> answer;

		@Override
		public SlotCalendar resolve(SlotQuery query) {
			return this.answer.apply(query);
		}

		@Override
		public SlotDay capacityOn(UUID branchId, LocalDate date) {
			throw new UnsupportedOperationException();
		}

	}

	final Map<UUID, Long> prices = new ConcurrentHashMap<>();

	final Map<UUID, UUID> variants = new ConcurrentHashMap<>();

	final Set<UUID> soldOut = ConcurrentHashMap.newKeySet();

	/** The slot calendar: one day's 09:30–10:00 slot with this status, or a closed day, or out of the horizon. */
	SlotStatus slotStatus = SlotStatus.AVAILABLE;

	boolean dayOpen = true;

	boolean pickupEnabled = true;

	String horizonViolation;

	UUID branch;

	UUID latte;

	String phone;

	String access;

	String csrf;

	@BeforeEach
	void setUp() throws Exception {
		this.branch = UuidV7.generate();
		this.latte = UuidV7.generate();
		this.prices.put(this.latte, 50000L);
		this.variants.put(this.latte, UuidV7.generate());
		when(this.resolver.resolve(any(), anyList(), any()))
			.thenAnswer(call -> new ResolvedSelections(
					call.<List<SelectionRequest>>getArgument(1).stream().map(this::resolve).toList(), "fp"));
		this.slots.answer = this::calendar;
		signIn("Ngọc Hà");
	}

	@Test
	void aValidCartPreviewsWithServerPricesTheSlotPayAtStoreAndTheProfileAsRecipient() throws Exception {
		add(2);

		MockHttpServletResponse preview = preview(scheduled("09:30"));

		assertThat(preview.getStatus()).as(preview.getContentAsString()).isEqualTo(200);
		String body = preview.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<Integer>read(body, "$.cartVersion")).isEqualTo(1);
		assertThat(JsonPath.<Integer>read(body, "$.lines[0].unitPrice")).isEqualTo(50000);
		assertThat(JsonPath.<String>read(body, "$.lines[0].priceChange")).isEqualTo("UNCHANGED");
		assertThat(JsonPath.<Integer>read(body, "$.lines[0].netLineTotal")).isEqualTo(100000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.grossProductSubtotal")).isEqualTo(100000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.orderDiscountTotal")).isZero();
		assertThat(JsonPath.<Integer>read(body, "$.totals.grandTotal")).isEqualTo(100000);
		assertThat(JsonPath.<String>read(body, "$.fulfillment.status")).isEqualTo("OK");
		assertThat(JsonPath.<String>read(body, "$.fulfillment.slotEnd")).isEqualTo("10:00");
		assertThat(JsonPath.<String>read(body, "$.payment.method")).isEqualTo("PAY_AT_STORE");
		assertThat(JsonPath.<String>read(body, "$.payment.prepaymentRequirement")).isEqualTo("NOT_REQUIRED");
		assertThat(JsonPath.<List<String>>read(body, "$.availablePaymentMethods[*].method"))
			.containsExactly("PAY_AT_STORE");
		assertThat(JsonPath.<List<?>>read(body, "$.appliedPromotions")).isEmpty();
		assertThat(body).contains("\"coupon\":null");
		assertThat(JsonPath.<String>read(body, "$.recipient.name")).isEqualTo("Ngọc Hà");
		assertThat(JsonPath.<String>read(body, "$.recipient.phone")).isEqualTo(this.phone);
		assertThat(JsonPath.<String>read(body, "$.fingerprint")).hasSize(64);
		Instant slotStart = ZonedDateTime.of(DAY, LocalTime.of(9, 30), BranchTime.DEFAULT_ZONE).toInstant();
		verify(this.resolver, atLeastOnce()).resolve(eq(this.branch), anyList(), eq(slotStart));
	}

	@Test
	void aHigherPriceNeedsAcknowledgingAndALowerOneIsOnlyShown() throws Exception {
		add(1);
		this.prices.put(this.latte, 55000L);

		String higher = preview(scheduled("09:30")).getContentAsString();

		assertThat(JsonPath.<String>read(higher, "$.pricingResult")).isEqualTo("REQUIRES_ACKNOWLEDGMENT");
		assertThat(JsonPath.<Integer>read(higher, "$.lines[0].previousUnitPrice")).isEqualTo(50000);
		assertThat(JsonPath.<String>read(higher, "$.lines[0].priceChange")).isEqualTo("INCREASED");
		assertThat(JsonPath.<List<String>>read(higher, "$.issues[*].code")).containsExactly("PRICE_INCREASED");
		assertThat(JsonPath.<List<String>>read(higher, "$.issues[*].severity")).containsExactly("ACK_REQUIRED");

		this.prices.put(this.latte, 45000L);
		String lower = preview(scheduled("09:30")).getContentAsString();
		assertThat(JsonPath.<String>read(lower, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<List<String>>read(lower, "$.lines[0].issues[*].code")).containsExactly("PRICE_DECREASED");
		assertThat(JsonPath.<List<String>>read(lower, "$.issues[*].severity")).containsExactly("INFO");
	}

	@Test
	void aSoldOutItemOrAnEmptyCartBlocks() throws Exception {
		String empty = preview(scheduled("09:30")).getContentAsString();
		assertThat(JsonPath.<String>read(empty, "$.pricingResult")).isEqualTo("BLOCKED");
		assertThat(JsonPath.<List<String>>read(empty, "$.issues[*].code")).containsExactly("CART_EMPTY");
		assertThat(JsonPath.<List<?>>read(empty, "$.lines")).isEmpty();

		add(1);
		this.soldOut.add(this.latte);
		String out = preview(scheduled("09:30")).getContentAsString();
		assertThat(JsonPath.<String>read(out, "$.pricingResult")).isEqualTo("BLOCKED");
		assertThat(JsonPath.<List<String>>read(out, "$.lines[0].issues[*].code")).containsExactly("PRODUCT_SOLD_OUT");
		assertThat(JsonPath.<List<String>>read(out, "$.issues[*].severity")).containsExactly("BLOCKING");
	}

	@Test
	void aFullPassedClosedOrTooFarSlotBlocks() throws Exception {
		add(1);

		this.slotStatus = SlotStatus.FULL;
		assertBlockedBy(preview(scheduled("09:30")), "SLOT_FULL");
		this.slotStatus = SlotStatus.CUTOFF_PASSED;
		assertBlockedBy(preview(scheduled("09:30")), "SLOT_CUTOFF_PASSED");
		this.slotStatus = SlotStatus.AVAILABLE;
		this.dayOpen = false;
		assertBlockedBy(preview(scheduled("09:30")), "BRANCH_CLOSED_ON_DATE");
		this.dayOpen = true;
		this.horizonViolation = "BEYOND_HORIZON";
		assertBlockedBy(preview(scheduled("09:30")), "BEYOND_ADVANCE_HORIZON");
		this.horizonViolation = "DATE_IN_PAST";
		assertBlockedBy(preview(scheduled("09:30")), "SLOT_CUTOFF_PASSED");
		this.horizonViolation = null;
		MockHttpServletResponse notASlot = preview(scheduled("09:45"));
		assertThat(notASlot.getStatus()).as(notASlot.getContentAsString()).isEqualTo(400);
	}

	/** Review of #128: a Branch without PICKUP is not a closed date; only horizon violations become issues. */
	@Test
	void pickupTurnedOffIsNotAvailableAndAnUnexpectedSlotViolationIsNotHidden() throws Exception {
		add(1);

		this.pickupEnabled = false;
		this.dayOpen = false;
		assertBlockedBy(preview(scheduled("09:30")), "FULFILLMENT_TYPE_NOT_AVAILABLE");
		this.pickupEnabled = true;
		this.dayOpen = true;
		this.horizonViolation = "BELOW_ONE";
		MockHttpServletResponse unexpected = preview(scheduled("09:30"));
		assertThat(unexpected.getStatus()).as(unexpected.getContentAsString()).isEqualTo(400);
		assertThat(JsonPath.<String>read(unexpected.getContentAsString(), "$.code")).isEqualTo("VALIDATION_FAILED");
	}

	@Test
	void theFingerprintStaysForTheSameCartAndInputAndChangesWithAnyOfThem() throws Exception {
		add(1);
		String first = fingerprint(scheduled("09:30"));

		assertThat(fingerprint(scheduled("09:30"))).isEqualTo(first);
		this.prices.put(this.latte, 52000L);
		String repriced = fingerprint(scheduled("09:30"));
		assertThat(repriced).isNotEqualTo(first);
		this.prices.put(this.latte, 50000L);
		assertThat(fingerprint(scheduled("09:30"))).isEqualTo(first);
		assertThat(fingerprint(scheduled("09:30").replace("}}", "}, \"recipient\": {\"name\": \"Minh\", \"phone\": \""
				+ this.phone + "\"}}"))).isNotEqualTo(first);
		add(1);
		assertThat(fingerprint(scheduled("09:30"))).as("the Cart changed").isNotEqualTo(first);
	}

	@Test
	void aBranchOfferingQrShowsWhatToPrepayAndWhen() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "PERCENTAGE", 3333L);
		add(1);

		String body = preview(withPayment(scheduled("09:30"), "MANUAL_QR_TRANSFER")).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<String>read(body, "$.payment.method")).isEqualTo("MANUAL_QR_TRANSFER");
		assertThat(JsonPath.<String>read(body, "$.payment.prepaymentRequirement"))
			.isEqualTo("PARTIAL_PREPAYMENT_REQUIRED");
		// 33.33% of 50 000 = 16 665, rounded up to whole VND.
		assertThat(JsonPath.<Integer>read(body, "$.payment.requiredPrepaymentAmount")).isEqualTo(16_665);
		assertThat(JsonPath.<Integer>read(body, "$.payment.paymentDueInMinutes")).isEqualTo(15);
		assertThat(JsonPath.<List<String>>read(body, "$.availablePaymentMethods[*].method"))
			.containsExactly("PAY_AT_STORE", "MANUAL_QR_TRANSFER");
		assertThat(JsonPath.<Integer>read(body, "$.availablePaymentMethods[0].requiredPrepaymentAmount")).isZero();
		assertThat(JsonPath.<Object>read(body, "$.availablePaymentMethods[0].paymentDueInMinutes")).isNull();
		assertThat(JsonPath.<Integer>read(body, "$.availablePaymentMethods[1].requiredPrepaymentAmount"))
			.isEqualTo(16_665);
	}

	@Test
	void aBranchWithoutQrListsOnlyPayAtStore() throws Exception {
		add(1);

		String body = preview(scheduled("09:30")).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<List<String>>read(body, "$.availablePaymentMethods[*].method"))
			.containsExactly("PAY_AT_STORE");
	}

	@Test
	void theFingerprintCoversThePaymentMethodAndItsRule() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		add(1);
		String atStore = fingerprint(scheduled("09:30"));
		String byQr = fingerprint(withPayment(scheduled("09:30"), "MANUAL_QR_TRANSFER"));

		assertThat(byQr).isNotEqualTo(atStore);
		assertThat(fingerprint(withPayment(scheduled("09:30"), "PAY_AT_STORE"))).as("the default").isEqualTo(atStore);
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "FIXED", 20_000L);
		assertThat(fingerprint(withPayment(scheduled("09:30"), "MANUAL_QR_TRANSFER"))).as("the Branch's rule changed")
			.isNotEqualTo(byQr);
	}

	@Test
	void aBranchOfferingNoMethodBlocksEveryCheckout() throws Exception {
		PaymentConfigFixtures.stopPayAtStore(this.jdbc, this.branch);
		add(1);

		for (String method : List.of("PAY_AT_STORE", "MANUAL_QR_TRANSFER")) {
			String body = preview(withPayment(scheduled("09:30"), method)).getContentAsString();
			assertThat(JsonPath.<String>read(body, "$.pricingResult")).as(method).isEqualTo("BLOCKED");
			assertThat(JsonPath.<List<String>>read(body, "$.issues[*].code")).as(method)
				.containsExactly("PAYMENT_METHOD_NOT_AVAILABLE");
			assertThat(JsonPath.<List<Object>>read(body, "$.availablePaymentMethods")).as(method).isEmpty();
		}
	}

	private static String withPayment(String json, String method) {
		return json.replace("}}", "}, \"paymentMethod\": \"" + method + "\"}");
	}

	@Test
	void thePreviewWritesNothing() throws Exception {
		add(1);
		this.prices.put(this.latte, 55000L);
		long slotRows = this.jdbc.sql("SELECT COUNT(*) FROM ful_slot_capacity").query(Long.class).single();

		preview(scheduled("09:30"));
		preview(scheduled("09:30"));

		assertThat(this.jdbc.sql("""
				SELECT i.last_seen_unit_price FROM crt_cart_item i JOIN crt_cart c ON c.id = i.cart_id
				WHERE c.branch_id = ?
				""").param(UuidBinary.toBytes(this.branch)).query(Long.class).single()).isEqualTo(50000L);
		assertThat(this.jdbc.sql("SELECT version FROM crt_cart WHERE branch_id = ?")
			.param(UuidBinary.toBytes(this.branch))
			.query(Long.class)
			.single()).isEqualTo(1L);
		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM ful_slot_capacity").query(Long.class).single())
			.isEqualTo(slotRows);
	}

	@Test
	void outsideTheScopeIsBlockedOrRefused() throws Exception {
		add(1);

		String asap = preview("{\"fulfillment\": {\"type\": \"PICKUP\", \"timing\": \"ASAP\"}}").getContentAsString();
		assertThat(JsonPath.<List<String>>read(asap, "$.issues[*].code")).containsExactly("FULFILLMENT_TYPE_NOT_AVAILABLE");
		String qr = preview(scheduled("09:30").replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"))
			.getContentAsString();
		assertThat(JsonPath.<String>read(qr, "$.pricingResult")).isEqualTo("BLOCKED");
		assertThat(JsonPath.<List<String>>read(qr, "$.issues[*].code")).containsExactly("PAYMENT_METHOD_NOT_AVAILABLE");
		// A coupon that cannot be a code (Decision BT3).
		assertThat(preview(scheduled("09:30").replace("}}", "}, \"couponCode\": \"HA YI\"}")).getStatus())
			.isEqualTo(400);
		assertThat(preview(scheduled("09:30").replace("}}", "}, \"recipient\": {\"name\": \"Minh\", \"phone\": \"123\"}}"))
			.getStatus()).isEqualTo(400);
		assertThat(preview("{\"fulfillment\": {\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\"}}").getStatus())
			.isEqualTo(400);
		String given = preview(scheduled("09:30").replace("}}",
				"}, \"recipient\": {\"name\": \" Minh \", \"phone\": \"0901 234 567\"}}"))
			.getContentAsString();
		assertThat(JsonPath.<String>read(given, "$.recipient.name")).isEqualTo("Minh");
		assertThat(JsonPath.<String>read(given, "$.recipient.phone")).isEqualTo("+84901234567");
		MockHttpServletResponse noCsrf = this.mvc
			.perform(post(previewPath()).contentType(MediaType.APPLICATION_JSON)
				.content(scheduled("09:30"))
				.cookie(new Cookie("hy_c_at", this.access), new Cookie("hy_c_csrf", this.csrf)))
			.andReturn()
			.getResponse();
		assertThat(noCsrf.getStatus()).isEqualTo(403);
	}

	// --- promotions (S11, Decision BT) -----------------------------------------------------------------------------

	@Test
	void anAutomaticOrderPromotionAtTheBranchIsTakenOffAndSplitOverTheLinesWithoutConsumingIt() throws Exception {
		add(2);
		UUID tea = UuidV7.generate();
		this.prices.put(tea, 30000L);
		this.variants.put(tea, UuidV7.generate());
		add(tea, 1);
		UUID promotion = running(config(ActivationType.AUTOMATIC, percent(1000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE));

		String body = preview(scheduled("09:30")).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<String>read(body, "$.appliedPromotions[0].promotionId")).isEqualTo(promotion.toString());
		assertThat(JsonPath.<Integer>read(body, "$.appliedPromotions[0].amount")).isEqualTo(13000);
		assertThat(JsonPath.<Boolean>read(body, "$.appliedPromotions[0].viaCoupon")).isFalse();
		assertThat(body).contains("\"coupon\":null");
		assertThat(JsonPath.<Integer>read(body, "$.totals.grossProductSubtotal")).isEqualTo(130000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.orderDiscountTotal")).isEqualTo(13000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.grandTotal")).isEqualTo(117000);
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[*].orderDiscountAllocated"))
			.containsExactlyInAnyOrder(10000, 3000);
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[*].netLineTotal")).containsExactlyInAnyOrder(90000,
				27000);
		assertThat(usages(promotion)).isZero();
	}

	@Test
	void aProductDiscountComesFirstAndTheOrderDiscountTakesWhatIsLeft() throws Exception {
		add(2);
		UUID tea = UuidV7.generate();
		this.prices.put(tea, 30000L);
		this.variants.put(tea, UuidV7.generate());
		add(tea, 1);
		PromotionConfig order = config(ActivationType.AUTOMATIC, percent(1000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE);
		running(order);
		UUID onLatte = running(new PromotionConfig(order.code() + "P", "Giảm latte", null, ActivationType.AUTOMATIC,
				0, null, null, fixed(5000),
				new Scope(ScopeType.PRODUCT, List.of(new PromotionConfig.Target(TargetType.PRODUCT, this.latte, false))),
				new Stacking(StackingMode.STACKABLE, StackingGroup.PRODUCT_DISCOUNT, null), order.eligibility(),
				Limits.NONE, null, null));

		String body = preview(scheduled("09:30")).getContentAsString();

		// 5,000 off each latte (10,000), then 10% of the 120,000 left (Decision BU3, BU6).
		assertThat(JsonPath.<String>read(body, "$.appliedPromotions[0].promotionId")).isEqualTo(onLatte.toString());
		assertThat(JsonPath.<String>read(body, "$.appliedPromotions[0].scope")).isEqualTo("PRODUCT");
		assertThat(JsonPath.<Integer>read(body, "$.totals.productDiscountTotal")).isEqualTo(10000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.orderDiscountTotal")).isEqualTo(12000);
		assertThat(JsonPath.<Integer>read(body, "$.totals.grandTotal")).isEqualTo(108000);
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[*].productDiscountAmount"))
			.containsExactlyInAnyOrder(10000, 0);
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[*].netLineTotal")).containsExactlyInAnyOrder(81000,
				27000);
	}

	@Test
	void simulateGivesWhatThePreviewGivesWithoutConsumingAndKeepsToTheStaffsBranches() throws Exception {
		add(2);
		UUID tea = UuidV7.generate();
		this.prices.put(tea, 30000L);
		this.variants.put(tea, UuidV7.generate());
		add(tea, 1);
		PromotionConfig order = config(ActivationType.AUTOMATIC, percent(1000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE);
		UUID orderPromotion = running(order);
		running(new PromotionConfig(order.code() + "P", "Giảm latte", null, ActivationType.AUTOMATIC, 0, null, null,
				fixed(5000),
				new Scope(ScopeType.PRODUCT, List.of(new PromotionConfig.Target(TargetType.PRODUCT, this.latte, false))),
				new Stacking(StackingMode.STACKABLE, StackingGroup.PRODUCT_DISCOUNT, null), order.eligibility(),
				Limits.NONE, null, null));
		String preview = preview(scheduled("09:30")).getContentAsString();
		String simulate = """
				{"branchId": "%s", "lines": [{"productId": "%s", "quantity": 2}, {"productId": "%s", "quantity": 1},
				 {"productId": "%s", "quantity": 1}],
				 "fulfillment": {"type": "PICKUP", "requestedDate": "%s", "slotStart": "09:30"}}
				""".formatted(this.branch, this.latte, tea, UuidV7.generate(), DAY);
		BackofficeAuth backoffice = new BackofficeAuth(this.mvc, this.clock);
		Session admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));

		MockHttpServletResponse simulated = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content(simulate), admin, true);

		assertThat(simulated.getStatus()).as(simulated.getContentAsString()).isEqualTo(200);
		String body = simulated.getContentAsString();
		assertThat(JsonPath.<List<Object>>read(body, "$.appliedPromotions"))
			.isEqualTo(JsonPath.<List<Object>>read(preview, "$.appliedPromotions"));
		assertThat(JsonPath.<Integer>read(body, "$.totals.productDiscountTotal"))
			.isEqualTo(JsonPath.<Integer>read(preview, "$.totals.productDiscountTotal"));
		assertThat(JsonPath.<Integer>read(body, "$.totals.orderDiscountTotal"))
			.isEqualTo(JsonPath.<Integer>read(preview, "$.totals.orderDiscountTotal"));
		assertThat(JsonPath.<Integer>read(body, "$.totals.total"))
			.isEqualTo(JsonPath.<Integer>read(preview, "$.totals.grandTotal"));
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[0:2].netLineTotal"))
			.containsExactly(81000, 27000);
		// A line the Catalog cannot price is shown with its issue and takes nothing.
		assertThat(JsonPath.<Object>read(body, "$.lines[2].unitPrice")).isNull();
		assertThat(JsonPath.<List<String>>read(body, "$.lines[2].issues")).containsExactly("PRODUCT_NOT_FOUND");
		assertThat(usages(orderPromotion)).isZero();

		// A Branch outside the staff member's scope is refused.
		MockHttpServletResponse other = backoffice.perform(post("/api/backoffice/v1/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi Khác", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(("S-" + UuidV7.generate().toString().substring(24)).toUpperCase())), admin, true);
		assertThat(other.getStatus()).as(other.getContentAsString()).isEqualTo(201);
		UUID user = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(user, UUID.fromString(JsonPath.read(other.getContentAsString(), "$.branchId")),
				"MANAGER");
		MockHttpServletResponse outside = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content(simulate), this.fixtures.openSession(user), true);
		assertThat(outside.getStatus()).as(outside.getContentAsString()).isEqualTo(403);
		assertThat(JsonPath.<String>read(outside.getContentAsString(), "$.code")).isEqualTo("BRANCH_SCOPE_DENIED");
	}

	@Test
	void simulateRefusesNullLinesAndOptionItems() throws Exception {
		BackofficeAuth backoffice = new BackofficeAuth(this.mvc, this.clock);
		Session admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		String fulfillment = "\"fulfillment\": {\"type\": \"PICKUP\", \"requestedDate\": \"%s\", \"slotStart\": \"09:30\"}"
			.formatted(DAY);

		MockHttpServletResponse nullLine = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"branchId\": \"%s\", \"lines\": [null], %s}".formatted(this.branch, fulfillment)), admin,
				true);
		MockHttpServletResponse nullItem = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"branchId\": \"%s\", \"lines\": [{\"productId\": \"%s\", \"quantity\": 1, \"optionItemIds\": [null]}], %s}"
				.formatted(this.branch, this.latte, fulfillment)), admin, true);

		assertThat(nullLine.getStatus()).as(nullLine.getContentAsString()).isEqualTo(400);
		assertThat(JsonPath.<List<String>>read(nullLine.getContentAsString(), "$.errors[*].field"))
			.containsExactly("lines[0]");
		assertThat(nullItem.getStatus()).as(nullItem.getContentAsString()).isEqualTo(400);
		assertThat(JsonPath.<List<String>>read(nullItem.getContentAsString(), "$.errors[*].field"))
			.containsExactly("lines[0].optionItemIds[0]");
	}

	@Test
	void theDailyLimitCountsTheDayTheOrderIsPlaced() throws Exception {
		UUID daily = running(config(ActivationType.AUTOMATIC, fixed(5000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, new Limits(null, null, 1, null)));
		consumed(daily);
		BackofficeAuth backoffice = new BackofficeAuth(this.mvc, this.clock);
		Session admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		String simulate = """
				{"branchId": "%s", "lines": [{"productId": "%s", "quantity": 1}],
				 "fulfillment": {"type": "PICKUP", "requestedDate": "%s", "slotStart": "09:30"}, "at": %s}""";

		String today = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content(simulate.formatted(this.branch, this.latte, DAY, "null")), admin, true)
			.getContentAsString();
		String later = backoffice.perform(post("/api/backoffice/v1/promotions/simulate")
			.contentType(MediaType.APPLICATION_JSON)
			.content(simulate.formatted(this.branch, this.latte, DAY,
					"\"" + Instant.now().plus(java.time.Duration.ofDays(2)) + "\"")), admin, true)
			.getContentAsString();

		// Used up today; an order placed two days later counts its own day (Decision BU1).
		assertThat(JsonPath.<Integer>read(today, "$.totals.orderDiscountTotal")).as(today).isZero();
		assertThat(JsonPath.<Integer>read(later, "$.totals.orderDiscountTotal")).as(later).isEqualTo(5000);
	}

	@Test
	void theWindowGoesByWhenTheOrderIsPlacedNotByTheSlot() throws Exception {
		add(1);
		PromotionConfig base = config(ActivationType.AUTOMATIC, fixed(5000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE);
		// Ends in an hour: the slot is tomorrow, but the order is placed now (Decision BU1).
		running(new PromotionConfig(base.code(), base.name(), null, ActivationType.AUTOMATIC, 0, null,
				Instant.now().plusSeconds(3600), base.benefit(), base.scope(), base.stacking(), base.eligibility(),
				Limits.NONE, null, null));

		String body = preview(scheduled("09:30")).getContentAsString();

		assertThat(JsonPath.<Integer>read(body, "$.totals.orderDiscountTotal")).isEqualTo(5000);
	}

	@Test
	void aPromotionOfAnotherBranchOrAPausedOneIsNotTaken() throws Exception {
		add(1);
		running(config(ActivationType.AUTOMATIC, fixed(5000), StackingMode.STACKABLE, 0,
				new Eligibility(List.of(UuidV7.generate()), null, null, null, null, null, false), Limits.NONE));
		UUID paused = running(config(ActivationType.AUTOMATIC, fixed(5000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE));
		Promotion pausing = this.promotions.findById(paused).orElseThrow();
		pausing.pause(Instant.now());
		this.promotions.save(pausing);

		String body = preview(scheduled("09:30")).getContentAsString();

		assertThat(JsonPath.<List<?>>read(body, "$.appliedPromotions")).isEmpty();
		assertThat(JsonPath.<Integer>read(body, "$.totals.grandTotal")).isEqualTo(50000);
	}

	@Test
	void theCartHoldsItsCouponAndThePreviewAppliesItUnlessTheRequestNamesAnother() throws Exception {
		add(2);
		UUID promotion = running(config(ActivationType.COUPON, fixed(20000), StackingMode.EXCLUSIVE, 0,
				Eligibility.NONE, Limits.NONE));
		String code = coupon(promotion);

		MockHttpServletResponse attached = attach(code.toLowerCase(Locale.ROOT));

		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(attached.getContentAsString(), "$.couponCode")).isEqualTo(code);
		assertThat(JsonPath.<Integer>read(attached.getContentAsString(), "$.version")).isEqualTo(2);
		String fromCart = preview(scheduled("09:30")).getContentAsString();
		assertThat(JsonPath.<String>read(fromCart, "$.coupon.code")).isEqualTo(code);
		assertThat(JsonPath.<String>read(fromCart, "$.coupon.status")).isEqualTo("APPLIED");
		assertThat(JsonPath.<Boolean>read(fromCart, "$.appliedPromotions[0].viaCoupon")).isTrue();
		assertThat(JsonPath.<Integer>read(fromCart, "$.totals.grandTotal")).isEqualTo(80000);
		assertThat(JsonPath.<List<?>>read(fromCart, "$.issues")).isEmpty();

		String other = preview(withCoupon("NOPE" + code, false)).getContentAsString();
		assertThat(JsonPath.<String>read(other, "$.pricingResult")).isEqualTo("VALID");
		assertThat(JsonPath.<String>read(other, "$.coupon.status")).isEqualTo("NOT_APPLIED");
		assertThat(JsonPath.<String>read(other, "$.coupon.reason")).isEqualTo("COUPON_INVALID");
		assertThat(JsonPath.<List<String>>read(other, "$.issues[*].code")).containsExactly("COUPON_INVALID");
		assertThat(JsonPath.<List<String>>read(other, "$.issues[*].severity")).containsExactly("INFO");
		assertThat(JsonPath.<Integer>read(other, "$.totals.grandTotal")).isEqualTo(100000);
		assertThat(JsonPath.<String>read(other, "$.fingerprint"))
			.isNotEqualTo(JsonPath.<String>read(fromCart, "$.fingerprint"));

		MockHttpServletResponse removed = perform(delete(couponPath()));
		assertThat(removed.getStatus()).isEqualTo(200);
		assertThat(removed.getContentAsString()).contains("\"couponCode\":null");
		assertThat(JsonPath.<List<?>>read(preview(scheduled("09:30")).getContentAsString(), "$.appliedPromotions"))
			.isEmpty();
		assertThat(usages(promotion)).isZero();
	}

	@Test
	void aCouponLostSinceThePreviousPreviewNeedsAcknowledging() throws Exception {
		add(2);
		UUID promotion = running(config(ActivationType.COUPON, fixed(20000), StackingMode.EXCLUSIVE, 0,
				new Eligibility(null, null, null, null, null, 150000L, false), Limits.NONE));
		String code = coupon(promotion);

		String unmet = preview(withCoupon(code, false)).getContentAsString();
		assertThat(JsonPath.<String>read(unmet, "$.coupon.reason")).isEqualTo("COUPON_NOT_ELIGIBLE");
		assertThat(JsonPath.<List<String>>read(unmet, "$.issues[*].severity")).containsExactly("INFO");
		assertThat(JsonPath.<String>read(unmet, "$.pricingResult")).isEqualTo("VALID");

		String lost = preview(withCoupon(code, true)).getContentAsString();
		assertThat(JsonPath.<String>read(lost, "$.pricingResult")).isEqualTo("REQUIRES_ACKNOWLEDGMENT");
		assertThat(JsonPath.<List<String>>read(lost, "$.issues[*].code")).containsExactly("COUPON_NOT_ELIGIBLE");
		assertThat(JsonPath.<List<String>>read(lost, "$.issues[*].severity")).containsExactly("ACK_REQUIRED");
	}

	@Test
	void aCouponOverItsLimitOrBeatenByALargerExclusivePromotionDoesNotApply() throws Exception {
		add(2);
		UUID limited = running(config(ActivationType.COUPON, fixed(20000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, new Limits(1, null, null, null)));
		String limitedCode = coupon(limited);
		consumed(limited);

		String exhausted = preview(withCoupon(limitedCode, false)).getContentAsString();
		assertThat(JsonPath.<String>read(exhausted, "$.coupon.reason")).isEqualTo("COUPON_USAGE_EXHAUSTED");

		UUID coupon = running(config(ActivationType.COUPON, fixed(20000), StackingMode.STACKABLE, 0,
				Eligibility.NONE, Limits.NONE));
		String code = coupon(coupon);
		// The exclusive one takes more than the coupon: the best set is it alone (Decision BU2).
		running(config(ActivationType.AUTOMATIC, fixed(30000), StackingMode.EXCLUSIVE, 0,
				new Eligibility(List.of(this.branch), null, null, null, null, null, false), Limits.NONE));

		String beaten = preview(withCoupon(code, false)).getContentAsString();
		assertThat(JsonPath.<String>read(beaten, "$.coupon.reason")).isEqualTo("COUPON_NOT_ELIGIBLE");
		assertThat(JsonPath.<Boolean>read(beaten, "$.appliedPromotions[0].viaCoupon")).isFalse();
		assertThat(JsonPath.<Integer>read(beaten, "$.totals.grandTotal")).isEqualTo(70000);
	}

	@Test
	void aCartCouponMustLookLikeACode() throws Exception {
		assertThat(attach("ab").getStatus()).isEqualTo(400);
		assertThat(attach("HA YI").getStatus()).isEqualTo(400);
		// No Cart yet: removing creates none.
		MockHttpServletResponse removed = perform(delete(couponPath()));
		assertThat(removed.getStatus()).isEqualTo(200);
		assertThat(removed.getContentAsString()).contains("\"cartId\":null");
		// Attaching creates the Cart; an unknown code is held all the same (BT3).
		MockHttpServletResponse attached = attach("CHUA-CO_MA");
		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(attached.getContentAsString(), "$.couponCode")).isEqualTo("CHUA-CO_MA");
		MockHttpServletResponse noCsrf = this.mvc
			.perform(put(couponPath()).contentType(MediaType.APPLICATION_JSON)
				.content("{\"couponCode\": \"HAYI10\"}")
				.cookie(new Cookie("hy_c_at", this.access), new Cookie("hy_c_csrf", this.csrf)))
			.andReturn()
			.getResponse();
		assertThat(noCsrf.getStatus()).isEqualTo(403);
	}

	// --- fakes ----------------------------------------------------------------------------------------------------

	private ResolvedLine resolve(SelectionRequest line) {
		Long price = this.prices.get(line.productId());
		if (price == null) {
			return new ResolvedLine(line.ref(), false, line.productId(), line.variantId(), List.of(), null, null, null,
					null, Map.of(), List.of(new Issue(IssueCode.PRODUCT_NOT_FOUND, null, null)), null, null, List.of());
		}
		boolean out = this.soldOut.contains(line.productId());
		return new ResolvedLine(line.ref(), !out, line.productId(), line.variantId(), List.of(), price,
				price * line.quantity(), out ? Availability.SOLD_OUT : Availability.AVAILABLE, Availability.AVAILABLE,
				Map.of(), out ? List.of(new Issue(IssueCode.PRODUCT_SOLD_OUT, null, null)) : List.of(),
				"Matcha Latte", "L", List.of());
	}

	private SlotCalendar calendar(SlotQuery query) {
		if (this.horizonViolation != null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("days", this.horizonViolation)));
		}
		List<PickupSlot> day = this.dayOpen
				? List.of(new PickupSlot(LocalTime.of(9, 30), LocalTime.of(10, 0), this.slotStatus, 10, null, 0, 0))
				: List.of();
		return new SlotCalendar(query.branchId(), List.of(new SlotDay(query.fromDate(), this.dayOpen, day)),
				this.pickupEnabled);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private String previewPath() {
		return "/api/customer/v1/branches/" + this.branch + "/checkout/preview";
	}

	private static String scheduled(String slotStart) {
		return "{\"fulfillment\": {\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\", \"requestedDate\": \"%s\", \"slotStart\": \"%s\"}}"
			.formatted(DAY, slotStart);
	}

	private MockHttpServletResponse preview(String json) throws Exception {
		return perform(post(previewPath()).contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private String fingerprint(String json) throws Exception {
		return JsonPath.read(preview(json).getContentAsString(), "$.fingerprint");
	}

	private void assertBlockedBy(MockHttpServletResponse response, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.pricingResult")).isEqualTo("BLOCKED");
		assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.issues[*].code")).containsExactly(code);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.fulfillment.status")).isEqualTo("BLOCKED");
	}

	private void add(int quantity) throws Exception {
		add(this.latte, quantity);
	}

	private void add(UUID product, int quantity) throws Exception {
		MockHttpServletResponse added = perform(post("/api/customer/v1/branches/" + this.branch + "/cart/items")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"productId\": \"%s\", \"variantId\": \"%s\", \"quantity\": %d}".formatted(product,
					this.variants.get(product), quantity)));
		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(200);
	}

	private String couponPath() {
		return "/api/customer/v1/branches/" + this.branch + "/cart/coupon";
	}

	private MockHttpServletResponse attach(String code) throws Exception {
		return perform(put(couponPath()).contentType(MediaType.APPLICATION_JSON)
			.content("{\"couponCode\": \"%s\"}".formatted(code)));
	}

	private static String withCoupon(String code, boolean appliedBefore) {
		return scheduled("09:30").replace("}}",
				"}, \"couponCode\": \"%s\", \"couponAppliedBefore\": %s}".formatted(code, appliedBefore));
	}

	/**
	 * A Promotion scheduled now; an AUTOMATIC one only at this test's Branch unless {@code eligibility} names
	 * Branches, so it cannot price other tests' checkouts.
	 */
	private UUID running(PromotionConfig config) {
		Instant now = Instant.now();
		Promotion promotion = Promotion.draft(config, now);
		promotion.schedule(now);
		return this.promotions.save(promotion).getId();
	}

	private PromotionConfig config(ActivationType activation, Benefit benefit, StackingMode mode, int priority,
			Eligibility eligibility, Limits limits) {
		Eligibility scoped = eligibility.branchIds().isEmpty()
				? new Eligibility(List.of(this.branch), eligibility.fulfillmentTypes(), eligibility.orderTypes(),
						eligibility.weekdays(), eligibility.timeWindows(), eligibility.minEligibleSubtotal(),
						eligibility.firstOrderOnly())
				: eligibility;
		return new PromotionConfig("T" + UuidV7.generate().toString().replace("-", "").substring(20).toUpperCase(),
				"Giảm test", null, activation, priority, null, null, benefit, new Scope(ScopeType.ORDER, null),
				new Stacking(mode, StackingGroup.ORDER_DISCOUNT, null), scoped, limits, null, null);
	}

	private static Benefit percent(long basisPoints) {
		return new Benefit(BenefitType.PERCENTAGE, basisPoints, null);
	}

	private static Benefit fixed(long amount) {
		return new Benefit(BenefitType.FIXED_AMOUNT, amount, null);
	}

	private String coupon(UUID promotion) {
		String code = "C" + UuidV7.generate().toString().replace("-", "").substring(18).toUpperCase();
		this.couponCodes.save(CouponCode.issue(promotion, code, Instant.now()));
		return code;
	}

	/** One use of {@code promotion} by another Customer's Order. */
	private void consumed(UUID promotion) {
		this.jdbc.sql("""
				INSERT INTO prm_promotion_usage (id, promotion_id, order_id, customer_id, branch_id, usage_action,
				  discount_amount, occurred_at)
				VALUES (?, ?, ?, ?, ?, 'CONSUME', 20000, ?)
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(promotion),
					UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(UuidV7.generate()),
					UuidBinary.toBytes(this.branch), Instant.now())
			.update();
		// And the counters Create Order moves with it (the preview reads those, BE #263).
		String day = java.time.LocalDate.ofInstant(Instant.now(), java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toString();
		for (String[] counter : new String[][] { { "TOTAL", "*" }, { "DAILY", day },
				{ "BRANCH", this.branch.toString().replace("-", "") } }) {
			this.jdbc.sql("""
					INSERT INTO prm_usage_counter (id, promotion_id, counter_scope, scope_key, used_count, updated_at)
					VALUES (?, ?, ?, ?, 1, ?) ON DUPLICATE KEY UPDATE used_count = used_count + 1
					""")
				.params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(promotion), counter[0], counter[1],
						Instant.now())
				.update();
		}
	}

	private long usages(UUID promotion) {
		return this.jdbc.sql("SELECT COUNT(*) FROM prm_promotion_usage WHERE promotion_id = ?")
			.params(UuidBinary.toBytes(promotion))
			.query(Long.class)
			.single();
	}

	private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
		return this.mvc
			.perform(request.header("X-CSRF-Token", this.csrf)
				.cookie(new Cookie("hy_c_at", this.access), new Cookie("hy_c_csrf", this.csrf)))
			.andReturn()
			.getResponse();
	}

	private void signIn(String displayName) throws Exception {
		String national = "03" + String.format("%08d", (Instant.now().toEpochMilli() * 10 + NEXT.getAndIncrement())
				% 100_000_000L);
		this.phone = "+84" + national.substring(1);
		UUID userId = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("INSERT INTO iam_user (id, status, created_at, updated_at) VALUES (?, 'ACTIVE', ?, ?)")
			.params(UuidBinary.toBytes(userId), now, now)
			.update();
		this.jdbc.sql("""
				INSERT INTO iam_login_identifier (id, user_id, identifier_type, normalized_value, verified_at, created_at,
				  updated_at)
				VALUES (?, ?, 'PHONE', ?, ?, ?, ?)
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(userId), this.phone, now, now, now)
			.update();
		this.jdbc.sql("""
				INSERT INTO iam_user_credential (user_id, password_hash, must_change_password, password_changed_at, updated_at)
				VALUES (?, ?, 0, ?, ?)
				""").params(UuidBinary.toBytes(userId), this.passwordEncoder.encode("ca phe sua da"), now, now).update();
		this.jdbc.sql("""
				INSERT INTO cus_customer_profile (id, user_id, display_name, created_at, updated_at, version)
				VALUES (?, ?, ?, ?, ?, 0)
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(userId), displayName, now, now)
			.update();
		MockHttpServletResponse login = this.mvc.perform(post("/api/customer/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"phone\": \"%s\", \"password\": \"ca phe sua da\"}".formatted(national)))
			.andReturn()
			.getResponse();
		assertThat(login.getStatus()).as(login.getContentAsString()).isEqualTo(200);
		this.access = login.getCookie("hy_c_at").getValue();
		this.csrf = login.getCookie("hy_c_csrf").getValue();
	}

}

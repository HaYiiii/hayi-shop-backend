package vn.hayi.shop.fulfillment.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StatementCounterConfiguration;
import vn.hayi.shop.StatementCounterConfiguration.StatementCounter;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.branch.api.BranchFulfillmentSummary;
import vn.hayi.shop.branch.api.BranchFulfillmentSummary.OrderingFacts;
import vn.hayi.shop.branch.application.BranchHoursService;
import vn.hayi.shop.branch.application.BranchService;
import vn.hayi.shop.branch.application.NewBranch;
import vn.hayi.shop.branch.application.WeeklyIntervalRequest;
import vn.hayi.shop.fulfillment.domain.BranchFulfillmentConfig;
import vn.hayi.shop.fulfillment.domain.FulfillmentType;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The batch reads of BE #126 give the same answers as the one-Branch reads, and the overbooking check reads a fixed
 * number of queries however many dates are claimed. Clock frozen on Monday 2030-01-07 10:00, Branch time; PICKUP
 * windows Monday 16–21 and Tuesday 09–10, 30-minute slots, cutoff 180, lead 30.
 */
@SpringBootTest
@AutoConfigureMockMvc // same context as PublicBranchesQueryCountTest: one MySQL container for both
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, StatementCounterConfiguration.class })
class BatchSlotReadsTest {

	static final ActorContext OWNER = ActorContext.staff(UUID.randomUUID(), null);

	static final LocalDate MONDAY = LocalDate.of(2030, 1, 7);

	@Autowired
	BranchService branches;

	@Autowired
	BranchHoursService hours;

	@Autowired
	FulfillmentConfigService configs;

	@Autowired
	PickupScheduleService schedules;

	@Autowired
	BranchFulfillmentSummary summary;

	@Autowired
	FulfillmentConfigStore store;

	@Autowired
	OverbookingCheck overbooking;

	@Autowired
	MutableClock clock;

	@Autowired
	StatementCounter statements;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactions;

	@BeforeEach
	void freeze() {
		this.clock.freezeAt(BranchTime.toInstant(MONDAY, LocalTime.of(10, 0), BranchTime.DEFAULT_ZONE));
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void orderingFactsOfManyBranchesMatchThoseAskedOneByOne() {
		Map<String, UUID> cases = new LinkedHashMap<>();
		cases.put("bookable", branchWithPickup(rules(true, 7, null)));
		UUID full = branchWithPickup(rules(true, 7, 1));
		seedUsage(full, MONDAY, LocalTime.of(16, 0), LocalTime.of(16, 30), 1);
		cases.put("first slot full", full);
		cases.put("pickup disabled", branchWithPickup(rules(false, 7, null)));
		cases.put("no config", activeBranch());
		cases.put("no bookable day", branchWithPickup(rules(true, 0, null)));
		cases.put("one-day horizon", branchWithPickup(rules(true, 1, null)));

		Map<UUID, OrderingFacts> batch = this.summary.orderingFacts(cases.values());

		assertThat(batch).containsOnlyKeys(cases.values());
		cases.forEach((name, branchId) -> assertThat(batch.get(branchId)).as(name)
			.isEqualTo(new OrderingFacts(this.summary.fulfillmentTypes(branchId),
					this.summary.earliestPickupAt(branchId).orElse(null))));
		assertThat(batch.get(full).earliestPickupAt())
			.isEqualTo(BranchTime.toInstant(MONDAY, LocalTime.of(16, 30), BranchTime.DEFAULT_ZONE));
		assertThat(this.summary.orderingFacts(List.of())).isEmpty();
	}

	@Test
	void overbookingCheckReadsTheSameNumberOfQueriesForOneOrManyClaimedDates() {
		UUID branchId = branchWithPickup(rules(true, 7, 1));
		seedUsage(branchId, MONDAY, LocalTime.of(16, 0), LocalTime.of(16, 30), 2);

		this.statements.reset();
		List<OverbookedSlotView> oneDate = check(branchId);
		int oneDateQueries = this.statements.count();

		seedUsage(branchId, MONDAY.plusDays(1), LocalTime.of(9, 0), LocalTime.of(9, 30), 2);
		seedUsage(branchId, MONDAY.plusDays(7), LocalTime.of(16, 0), LocalTime.of(16, 30), 2);
		seedUsage(branchId, MONDAY.plusDays(8), LocalTime.of(9, 30), LocalTime.of(10, 0), 2);
		this.statements.reset();
		List<OverbookedSlotView> manyDates = check(branchId);
		int manyDatesQueries = this.statements.count();

		assertThat(oneDate).hasSize(1);
		assertThat(manyDates).extracting(OverbookedSlotView::date)
			.containsExactly(MONDAY, MONDAY.plusDays(1), MONDAY.plusDays(7), MONDAY.plusDays(8));
		assertThat(manyDatesQueries).as("queries for 4 claimed dates (1 date: %d)", oneDateQueries)
			.isEqualTo(oneDateQueries);
	}

	private List<OverbookedSlotView> check(UUID branchId) {
		TransactionTemplate readOnly = new TransactionTemplate(this.transactions);
		readOnly.setReadOnly(true);
		return readOnly.execute(status -> {
			BranchFulfillmentConfig config = this.store.find(branchId, FulfillmentType.PICKUP).orElseThrow();
			return this.overbooking.after(config);
		});
	}

	private static FulfillmentRules rules(boolean enabled, int maxAdvanceDays, Integer maxOrders) {
		return new FulfillmentRules(enabled, false, maxAdvanceDays, 30, 180, 30, null, null, maxOrders, null, null);
	}

	private UUID branchWithPickup(FulfillmentRules rules) {
		UUID id = activeBranch();
		this.configs.replace(id, "PICKUP", rules, new ExpectedVersion(0), OWNER, null, null);
		this.schedules.replaceWeekly(id, "PICKUP",
				List.of(new ScheduleWindowInput(1, LocalTime.of(16, 0), LocalTime.of(21, 0), null, null),
						new ScheduleWindowInput(2, LocalTime.of(9, 0), LocalTime.of(10, 0), null, null)),
				new ExpectedVersion(1), OWNER, null, null);
		return id;
	}

	private UUID activeBranch() {
		UUID id = this.branches.create(new NewBranch("B-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
				"HaYi test", "1 Lê Lợi", null, null, "TP.HCM", null, null, null, null), OWNER, null, null)
			.branchId();
		this.hours.replaceWeekly(id,
				List.of(new WeeklyIntervalRequest(1, LocalTime.of(7, 0), LocalTime.of(21, 0)),
						new WeeklyIntervalRequest(2, LocalTime.of(7, 0), LocalTime.of(21, 0))),
				new ExpectedVersion(0), OWNER, null, null);
		this.branches.activate(id, null, OWNER, null, null);
		return id;
	}

	private void seedUsage(UUID branchId, LocalDate date, LocalTime start, LocalTime end, int orders) {
		this.jdbc.sql("""
				INSERT INTO ful_slot_capacity (id, branch_id, fulfillment_type, slot_date, slot_start_time,
				  slot_end_time, used_orders, used_items, updated_at)
				VALUES (?, ?, 'PICKUP', ?, ?, ?, ?, 0, UTC_TIMESTAMP(6))
				""")
			.params(UuidBinary.toBytes(UUID.randomUUID()), UuidBinary.toBytes(branchId), date, start.toString(),
					end.toString(), orders)
			.update();
	}

}

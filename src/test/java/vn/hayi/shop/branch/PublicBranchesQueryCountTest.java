package vn.hayi.shop.branch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StatementCounterConfiguration;
import vn.hayi.shop.StatementCounterConfiguration.StatementCounter;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.branch.application.BranchHoursService;
import vn.hayi.shop.branch.application.BranchService;
import vn.hayi.shop.branch.application.NewBranch;
import vn.hayi.shop.branch.application.WeeklyIntervalRequest;
import vn.hayi.shop.fulfillment.api.PickupSlots;
import vn.hayi.shop.fulfillment.api.SlotQuery;
import vn.hayi.shop.fulfillment.application.FulfillmentConfigService;
import vn.hayi.shop.fulfillment.application.FulfillmentRules;
import vn.hayi.shop.fulfillment.application.PickupScheduleService;
import vn.hayi.shop.fulfillment.application.ScheduleWindowInput;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Public {@code GET /branches} and the slot resolver read a fixed number of queries, whatever the number of Branches
 * or days (BE #126, follow-up of S1). Clock frozen on Monday 2030-01-07 10:00, Branch time.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, StatementCounterConfiguration.class })
class PublicBranchesQueryCountTest {

	static final ActorContext OWNER = ActorContext.staff(UUID.randomUUID(), null);

	static final LocalDate MONDAY = LocalDate.of(2030, 1, 7);

	@Autowired
	MockMvc mvc;

	@Autowired
	BranchService branches;

	@Autowired
	BranchHoursService hours;

	@Autowired
	FulfillmentConfigService configs;

	@Autowired
	PickupScheduleService schedules;

	@Autowired
	PickupSlots slots;

	@Autowired
	MutableClock clock;

	@Autowired
	StatementCounter statements;

	@BeforeEach
	void freeze() {
		this.clock.freezeAt(BranchTime.toInstant(MONDAY, LocalTime.of(10, 0), BranchTime.DEFAULT_ZONE));
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void publicListMakesTheSameNumberOfQueriesForOneOrFiveMoreBranches() throws Exception {
		UUID first = activeBranchWithPickup();
		int before = listQueries();

		for (int i = 0; i < 5; i++) {
			activeBranchWithPickup();
		}
		int after = listQueries();

		assertThat(after).as("queries for the list after adding 5 Branches (before: %d)", before).isEqualTo(before);
		String body = get("/api/public/v1/branches").getContentAsString();
		assertThat(JsonPath.<List<String>>read(body,
				"$.items[?(@.branchId == '" + first + "')].earliestPickupAt"))
			.containsExactly("2030-01-07T09:00:00Z");
		assertThat(JsonPath.<List<List<String>>>read(body, "$.items[?(@.branchId == '" + first + "')].fulfillmentTypes"))
			.containsExactly(List.of("PICKUP"));
	}

	@Test
	void resolverMakesTheSameNumberOfQueriesForOneOrSevenDays() {
		UUID branch = activeBranchWithPickup();

		this.statements.reset();
		this.slots.resolve(new SlotQuery(branch, MONDAY, 1, null, null));
		int oneDay = this.statements.count();
		this.statements.reset();
		this.slots.resolve(new SlotQuery(branch, MONDAY, 7, null, null));
		int sevenDays = this.statements.count();

		assertThat(sevenDays).as("queries for 7 days (1 day: %d)", oneDay).isEqualTo(oneDay);
	}

	private int listQueries() throws Exception {
		get("/api/public/v1/branches");
		this.statements.reset();
		MockHttpServletResponse response = get("/api/public/v1/branches");
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return this.statements.count();
	}

	private UUID activeBranchWithPickup() {
		UUID id = this.branches.create(new NewBranch("Q-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
				"HaYi test", "1 Lê Lợi", null, null, "TP.HCM", null, null, null, null), OWNER, null, null)
			.branchId();
		this.hours.replaceWeekly(id,
				List.of(new WeeklyIntervalRequest(1, LocalTime.of(7, 0), LocalTime.of(21, 0)),
						new WeeklyIntervalRequest(2, LocalTime.of(7, 0), LocalTime.of(21, 0))),
				new ExpectedVersion(0), OWNER, null, null);
		this.branches.activate(id, null, OWNER, null, null);
		this.configs.replace(id, "PICKUP",
				new FulfillmentRules(true, false, 7, 30, 180, 30, null, null, null, null, null), new ExpectedVersion(0),
				OWNER, null, null);
		this.schedules.replaceWeekly(id, "PICKUP",
				List.of(new ScheduleWindowInput(1, LocalTime.of(16, 0), LocalTime.of(21, 0), null, null),
						new ScheduleWindowInput(2, LocalTime.of(9, 0), LocalTime.of(10, 0), null, null)),
				new ExpectedVersion(1), OWNER, null, null);
		return id;
	}

	private MockHttpServletResponse get(String path) throws Exception {
		return this.mvc.perform(MockMvcRequestBuilders.get(path)).andReturn().getResponse();
	}

}

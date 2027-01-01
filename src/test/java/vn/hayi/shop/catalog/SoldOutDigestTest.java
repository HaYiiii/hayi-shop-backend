package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import vn.hayi.shop.notification.application.SoldOutDigestService;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The sold-out digest of BE #230 (Notification §14.4, §14.10, Decision BQ4) on a fixed clock, over real Catalog stops
 * set through the Sold-out actions: at 09:00 and 21:00 Branch time a Branch with stops tells every Staff who may
 * manage sold-out there, once per slot, how many items are stopped and how many reopened since its last digest.
 */
class SoldOutDigestTest extends BranchMenuTestSupport {

	static final LocalDate DAY = LocalDate.now(BranchTime.DEFAULT_ZONE).plusDays(1);

	@Autowired
	SoldOutDigestService digests;

	@Test
	void atNineAndTwentyOneABranchWithStopsTellsItsStaffOncePerSlot() throws Exception {
		UUID barista = staffAt(this.branch, "BARISTA");
		UUID manager = staffAt(this.branch, "MANAGER");
		staffAt(branch(true), "MANAGER"); // another Branch
		UUID left = staffAt(this.branch, "STAFF");
		this.fixtures.endAssignment(left, UUID.fromString(this.branch));
		Product tea = listedProduct(25000);
		Product latte = listedProduct(30000, 40000);
		seedListing(tea.id(), "PAUSED");
		seedVariant(latte, latte.variants().get(1), "SOLD_OUT");

		at(8, 59);
		assertThat(notices()).as("before 09:00 (yesterday's 21:00 is more than an hour old)").isEmpty();

		at(9, 0);
		at(9, 5);
		List<Map<String, Object>> morning = notices();
		assertThat(morning).extracting(notice -> notice.get("recipient"))
			.as("once per slot, to Staff with SOLD_OUT_MANAGE assigned here")
			.containsExactlyInAnyOrder(barista.toString(), manager.toString());
		assertThat(morning.getFirst()).containsEntry("notification_type", "SOLD_OUT_DIGEST")
			.containsEntry("priority_class", "STANDARD")
			.containsEntry("recipient_persona", "STAFF")
			.containsEntry("title_rendered", "Tóm tắt hết hàng 09:00 · HaYi menu")
			.containsEntry("body_rendered", "2 món đang hết hoặc tạm ngưng, 0 món đã mở lại từ lần trước.")
			.containsEntry("deep_link", "/branches/" + this.branch + "/sold-out");

		seedListing(tea.id(), "AVAILABLE");
		at(21, 0);

		List<Map<String, Object>> all = notices();
		assertThat(all).hasSize(4);
		assertThat(all.get(2)).containsEntry("title_rendered", "Tóm tắt hết hàng 21:00 · HaYi menu")
			.containsEntry("body_rendered", "1 món đang hết hoặc tạm ngưng, 1 món đã mở lại từ lần trước.");
	}

	@Test
	void aStoppedItemTakenOffTheMenuIsNeitherCountedNorReopened() throws Exception {
		staffAt(this.branch, "MANAGER");
		Product unlisted = listedProduct(25000);
		Product reopened = listedProduct(25000);
		Product stillPaused = listedProduct(25000);
		seedListing(unlisted.id(), "SOLD_OUT");
		seedListing(reopened.id(), "SOLD_OUT");
		seedListing(stillPaused.id(), "PAUSED");
		at(9, 0);
		assertThat(notices().getFirst()).containsEntry("body_rendered",
				"3 món đang hết hoặc tạm ngưng, 0 món đã mở lại từ lần trước.");

		unlist(unlisted.id());
		seedListing(reopened.id(), "AVAILABLE");
		at(21, 0);

		assertThat(notices().getLast()).as("Decision BQ5: only an item still on sale reopens")
			.containsEntry("body_rendered", "1 món đang hết hoặc tạm ngưng, 1 món đã mở lại từ lần trước.");
	}

	@Test
	void aBranchWhoseDigestFailsDoesNotStopTheOtherBranches() throws Exception {
		String other = branch(true);
		staffAt(other, "MANAGER");
		staffAt(this.branch, "MANAGER");
		seedListing(listedProduct(25000).id(), "PAUSED");
		// the other Branch has its own stop, listed there
		String home = this.branch;
		this.branch = other;
		try {
			seedListing(listedProduct(25000).id(), "PAUSED");
		}
		finally {
			this.branch = home;
		}
		String first = this.jdbc.sql("""
				SELECT BIN_TO_UUID(id) FROM brn_branch WHERE id IN (UUID_TO_BIN(?), UUID_TO_BIN(?))
				ORDER BY branch_code LIMIT 1""").params(this.branch, other).query(String.class).single();
		// an unreadable previous digest for whichever of the two runs first
		this.jdbc.sql("""
				INSERT INTO ntf_sold_out_digest (id, branch_id, digest_date, digest_slot, stopped_targets, sold_out_count,
				  reopened_count, created_at)
				VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(?), ?, '21:00', '{"broken": true}', 0, 0, UTC_TIMESTAMP(6))""")
			.params(first, DAY.minusDays(1))
			.update();
		String second = first.equals(this.branch) ? other : this.branch;

		at(9, 0);

		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM ntf_notification WHERE notification_type = 'SOLD_OUT_DIGEST'"
				+ " AND source_id = UUID_TO_BIN(?)").param(second).query(Long.class).single())
			.as("the Branch after the failing one still gets its digest")
			.isEqualTo(1);
	}

	@Test
	void aBranchWithNothingStoppedTellsNoOneButKeepsTheDigestForTheNextCount() throws Exception {
		staffAt(this.branch, "MANAGER");

		at(9, 0);

		assertThat(notices()).isEmpty();
		assertThat(digestRows(" AND sold_out_count = 0")).isEqualTo(1);
	}

	@Test
	void aSlotMoreThanAnHourLateIsNotSent() throws Exception {
		staffAt(this.branch, "MANAGER");
		seedListing(listedProduct(25000).id(), "PAUSED");

		at(10, 1);

		assertThat(notices()).isEmpty();
		assertThat(digestRows("")).isZero();
	}

	/** Runs the digest at {@code hour:minute} on {@link #DAY}, Branch time, then gives the clock back for requests. */
	private void at(int hour, int minute) {
		Instant instant = DAY.atTime(LocalTime.of(hour, minute)).atZone(BranchTime.DEFAULT_ZONE).toInstant();
		this.clock.freezeAt(instant);
		try {
			this.digests.run();
		}
		finally {
			this.clock.reset();
		}
	}

	private Product listedProduct(long... prices) throws Exception {
		Product product = product(category(null), prices);
		list(product.id());
		return product;
	}

	private UUID staffAt(String branchId, String role) {
		UUID userId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(userId, UUID.fromString(branchId), role);
		return userId;
	}

	private long digestRows(String condition) {
		return this.jdbc.sql("SELECT COUNT(*) FROM ntf_sold_out_digest WHERE branch_id = ?" + condition)
			.param(UuidBinary.toBytes(UUID.fromString(this.branch)))
			.query(Long.class)
			.single();
	}

	private List<Map<String, Object>> notices() {
		return this.jdbc.sql("""
				SELECT notification_type, priority_class, recipient_persona, BIN_TO_UUID(recipient_user_id) AS recipient,
				  title_rendered, body_rendered, deep_link
				FROM ntf_notification WHERE source_type = 'BRANCH' AND source_id = ? AND notification_type = 'SOLD_OUT_DIGEST'
				ORDER BY created_at, id
				""").param(UuidBinary.toBytes(UUID.fromString(this.branch))).query().listOfRows();
	}

}

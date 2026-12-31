package vn.hayi.shop.fulfillment.application;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.seed.StagingSeedContext;
import vn.hayi.shop.platform.seed.StagingSeedStep;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/**
 * Fulfillment's part of the staging seed (BE #198): PICKUP at the seeded Branch, 15-minute slots every day 07:30–20:30,
 * 15 minutes lead, up to 7 days ahead, 20 orders per slot. Left as it is once the Branch has a saved PICKUP config.
 */
@Component
class StagingSeedPickup implements StagingSeedStep {

	private final FulfillmentConfigService configs;

	private final PickupScheduleService schedules;

	private final JdbcClient jdbc;

	StagingSeedPickup(FulfillmentConfigService configs, PickupScheduleService schedules, JdbcClient jdbc) {
		this.configs = configs;
		this.schedules = schedules;
		this.jdbc = jdbc;
	}

	@Override
	public int order() {
		return 20;
	}

	@Override
	public void seed(StagingSeedContext context) {
		UUID branch = context.require(StagingSeedContext.BRANCH);
		if (this.jdbc.sql("SELECT COUNT(*) FROM ful_branch_fulfillment_config"
				+ " WHERE branch_id = ? AND fulfillment_type = 'PICKUP'")
			.param(UuidBinary.toBytes(branch))
			.query(Long.class)
			.single() > 0) {
			return;
		}
		ActorContext actor = ActorContext.staff(context.require(StagingSeedContext.OWNER_USER), null);
		long version = this.configs.replace(branch, "PICKUP",
				new FulfillmentRules(true, false, 7, 15, 60, 15, null, 30, 20, null, "Nhận tại quầy, đọc mã đơn."),
				new ExpectedVersion(0), actor, null, "staging-seed")
			.version();
		List<ScheduleWindowInput> week = new ArrayList<>();
		for (int day = 1; day <= 7; day++) {
			week.add(new ScheduleWindowInput(day, LocalTime.of(7, 30), LocalTime.of(20, 30), null, null));
		}
		this.schedules.replaceWeekly(branch, "PICKUP", week, new ExpectedVersion(version), actor, null, "staging-seed");
	}

}

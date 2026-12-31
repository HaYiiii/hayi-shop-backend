package vn.hayi.shop.branch.application;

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
 * Branch's part of the staging seed (BE #198): one Branch {@value #CODE}, open every day 07:00–21:00, {@code ACTIVE}.
 * Found by its code on a second run and left as it is.
 */
@Component
class StagingSeedBranch implements StagingSeedStep {

	static final String CODE = "UAT-HCM";

	private final BranchService branches;

	private final BranchHoursService hours;

	private final JdbcClient jdbc;

	StagingSeedBranch(BranchService branches, BranchHoursService hours, JdbcClient jdbc) {
		this.branches = branches;
		this.hours = hours;
		this.jdbc = jdbc;
	}

	@Override
	public int order() {
		return 10;
	}

	@Override
	public void seed(StagingSeedContext context) {
		UUID existing = this.jdbc.sql("SELECT id FROM brn_branch WHERE branch_code = ?")
			.param(CODE)
			.query((rs, row) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.optional()
			.orElse(null);
		if (existing != null) {
			context.put(StagingSeedContext.BRANCH, existing);
			return;
		}
		ActorContext actor = ActorContext.staff(context.require(StagingSeedContext.OWNER_USER), null);
		BranchView created = this.branches.create(new NewBranch(CODE, "HaYi UAT Nguyễn Huệ", "1 Nguyễn Huệ", "Bến Nghé",
				"Quận 1", "TP.HCM", null, null, null, null), actor, null, "staging-seed");
		UUID id = created.branchId();
		List<WeeklyIntervalRequest> week = new ArrayList<>();
		for (int day = 1; day <= 7; day++) {
			week.add(new WeeklyIntervalRequest(day, LocalTime.of(7, 0), LocalTime.of(21, 0)));
		}
		this.hours.replaceWeekly(id, week, new ExpectedVersion(created.version()), actor, null, "staging-seed");
		this.branches.activate(id, null, actor, null, "staging-seed");
		context.put(StagingSeedContext.BRANCH, id);
	}

}

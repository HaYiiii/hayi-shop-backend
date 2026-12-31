package vn.hayi.shop.identity.application;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.identity.application.StaffProvisioningService.BranchRole;
import vn.hayi.shop.identity.application.StaffProvisioningService.NewStaff;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.seed.StagingSeedContext;
import vn.hayi.shop.platform.seed.StagingSeedStep;
import vn.hayi.shop.shared.time.BranchTime;
import vn.hayi.shop.staff.api.StaffDirectory;

/**
 * Identity's part of the staging seed (BE #198). First it finds the Owner, who must exist through the bootstrap (Decision
 * K1) and acts for the rest. Last it provisions three staff at the seeded Branch: a MANAGER, a STAFF (counter) and a
 * BARISTA. Their temporary passwords are discarded, never logged: the Owner gives each a password with
 * {@code POST /staff/{staffId}/reset-password} (shown once). A login email that already exists is left as it is.
 */
class StagingSeedIdentity {

	/** Runs first: the Owner the other steps act for. */
	@Component
	static class Owner implements StagingSeedStep {

		private final JdbcClient jdbc;

		Owner(JdbcClient jdbc) {
			this.jdbc = jdbc;
		}

		@Override
		public int order() {
			return 0;
		}

		@Override
		public void seed(StagingSeedContext context) {
			UUID owner = this.jdbc.sql("""
					SELECT r.user_id FROM iam_user_store_role r JOIN iam_role role ON role.id = r.role_id
					WHERE role.code = 'OWNER' ORDER BY r.granted_at LIMIT 1""")
				.query((rs, row) -> UuidBinary.fromBytes(rs.getBytes(1)))
				.optional()
				.orElseThrow(() -> new IllegalStateException("Staging seed needs the Owner first: set "
						+ "HAYI_BOOTSTRAP_OWNER_EMAIL and HAYI_BOOTSTRAP_OWNER_PASSWORD (Decision K1)"));
			context.put(StagingSeedContext.OWNER_USER, owner);
		}

	}

	/** Runs last: the staff of the seeded Branch. */
	@Component
	static class Staff implements StagingSeedStep {

		private static final Logger LOG = LoggerFactory.getLogger(Staff.class);

		/** employee code, name, login email local part, Branch role */
		static final List<String[]> STAFF = List.of(new String[] { "UAT-MGR", "Quản lý UAT", "uat.manager", "MANAGER" },
				new String[] { "UAT-STF", "Thu ngân UAT", "uat.counter", "STAFF" },
				new String[] { "UAT-BAR", "Barista UAT", "uat.barista", "BARISTA" });

		private final StaffProvisioningService provisioning;

		private final JdbcClient jdbc;

		private final Clock clock;

		Staff(StaffProvisioningService provisioning, JdbcClient jdbc, Clock clock) {
			this.provisioning = provisioning;
			this.jdbc = jdbc;
			this.clock = clock;
		}

		@Override
		public int order() {
			return 50;
		}

		@Override
		public void seed(StagingSeedContext context) {
			UUID owner = context.require(StagingSeedContext.OWNER_USER);
			UUID branch = context.require(StagingSeedContext.BRANCH);
			LocalDate today = LocalDate.ofInstant(this.clock.instant(), BranchTime.DEFAULT_ZONE);
			for (String[] staff : STAFF) {
				String email = context.properties().staffEmail(staff[2]).toLowerCase(Locale.ROOT);
				if (loginExists(email)) {
					continue;
				}
				// the temporary password is dropped here on purpose: never logged (AQ3)
				this.provisioning.provision(
						new NewStaff(staff[0], staff[1], null, email, null, today,
								List.of(new StaffDirectory.NewAssignment(branch, "PRIMARY", today)),
								List.of(new BranchRole(branch, staff[3])), "TEMPORARY_PASSWORD"),
						owner, new ClientInfo(null, "staging-seed"));
				LOG.info("Staging seed: staff {} ({}) created; give a password with reset-password", email, staff[3]);
			}
		}

		private boolean loginExists(String email) {
			return this.jdbc.sql("SELECT COUNT(*) FROM iam_login_identifier"
					+ " WHERE identifier_type = 'EMAIL' AND normalized_value = ?")
				.param(email)
				.query(Long.class)
				.single() > 0;
		}

	}

}

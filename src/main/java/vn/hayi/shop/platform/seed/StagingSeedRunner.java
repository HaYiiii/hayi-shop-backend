package vn.hayi.shop.platform.seed;

import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seeds a staging environment for the UAT flow at startup when {@code HAYI_STAGING_SEED=true} (BE #198): a Branch with
 * hours and pickup slots, PAY_AT_STORE and MANUAL_QR_TRANSFER, a small menu and a few staff, after the Owner bootstrap
 * (Decision K1, which runs at {@link #AFTER_BOOTSTRAP} minus one). Idempotent, so it can stay on for a restart; turn it
 * off once seeded. Runs only on the {@code staging} and {@code local} profiles. Each step commits whole or not at all,
 * so a step that fails halfway leaves nothing and the next start does it again; a failing step stops the start, like a
 * failed migration.
 */
@Component
@Order(StagingSeedRunner.AFTER_BOOTSTRAP)
@EnableConfigurationProperties(StagingSeedProperties.class)
class StagingSeedRunner implements ApplicationRunner {

	/** The Owner bootstrap runs just before (Identity's {@code OwnerBootstrapRunner}). */
	static final int AFTER_BOOTSTRAP = Ordered.LOWEST_PRECEDENCE - 100;

	private static final Logger LOG = LoggerFactory.getLogger(StagingSeedRunner.class);

	private final StagingSeedProperties properties;

	private final List<StagingSeedStep> steps;

	private final Environment environment;

	private final TransactionTemplate transaction;

	StagingSeedRunner(StagingSeedProperties properties, List<StagingSeedStep> steps, Environment environment,
			PlatformTransactionManager transactions) {
		this.properties = properties;
		this.steps = steps;
		this.environment = environment;
		this.transaction = new TransactionTemplate(transactions);
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!this.properties.enabled()) {
			return;
		}
		if (!this.environment.acceptsProfiles(Profiles.of("staging | local"))) {
			throw new IllegalStateException(
					"The staging seed runs only on the staging and local profiles; unset HAYI_STAGING_SEED");
		}
		seed();
	}

	/** Runs every step in order, each in its own transaction; for tests and the runner. */
	void seed() {
		StagingSeedContext context = new StagingSeedContext(this.properties);
		this.steps.stream().sorted(Comparator.comparingInt(StagingSeedStep::order)).forEach(step -> {
			LOG.info("Staging seed: {}", step.getClass().getSimpleName());
			this.transaction.executeWithoutResult(status -> step.seed(context));
		});
		LOG.info("Staging seed: done");
	}

}

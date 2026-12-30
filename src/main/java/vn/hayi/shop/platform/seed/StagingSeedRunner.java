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

/**
 * Seeds a staging environment for the UAT flow at startup when {@code HAYI_STAGING_SEED=true} (BE #198): a Branch with
 * hours and pickup slots, PAY_AT_STORE and MANUAL_QR_TRANSFER, a small menu and a few staff, after the Owner bootstrap
 * (Decision K1). Idempotent, so it can stay on for a restart; turn it off once seeded. Refused on the {@code prod}
 * profile. A failing step stops the start, like a failed migration.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@EnableConfigurationProperties(StagingSeedProperties.class)
class StagingSeedRunner implements ApplicationRunner {

	private static final Logger LOG = LoggerFactory.getLogger(StagingSeedRunner.class);

	private final StagingSeedProperties properties;

	private final List<StagingSeedStep> steps;

	private final Environment environment;

	StagingSeedRunner(StagingSeedProperties properties, List<StagingSeedStep> steps, Environment environment) {
		this.properties = properties;
		this.steps = steps;
		this.environment = environment;
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!this.properties.enabled()) {
			return;
		}
		if (this.environment.acceptsProfiles(Profiles.of("prod"))) {
			throw new IllegalStateException("The staging seed never runs on the prod profile; unset HAYI_STAGING_SEED");
		}
		seed();
	}

	/** Runs every step in order; for tests and the runner. */
	void seed() {
		StagingSeedContext context = new StagingSeedContext(this.properties);
		this.steps.stream().sorted(Comparator.comparingInt(StagingSeedStep::order)).forEach(step -> {
			LOG.info("Staging seed: {}", step.getClass().getSimpleName());
			step.seed(context);
		});
		LOG.info("Staging seed: done");
	}

}

package vn.hayi.shop.platform.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * A deployment's required settings stop the start when missing or blank (BE #195 review): a variable set but empty
 * must not pass for a value.
 */
class RequiredSettingsTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(RequiredSettings.class)
		.withPropertyValues("hayi.required-settings[0]=hayi.storage.access-key",
				"hayi.required-settings[1]=hayi.storage.secret-key");

	@Test
	void everyRequiredSettingGivenStarts() {
		this.runner.withPropertyValues("hayi.storage.access-key=staging", "hayi.storage.secret-key=staging")
			.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void aBlankAccessKeyStopsTheStart() {
		this.runner.withPropertyValues("hayi.storage.access-key=", "hayi.storage.secret-key=staging")
			.run(context -> assertThat(context).getFailure()
				.rootCause()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("hayi.storage.access-key")
				.hasMessageNotContaining("hayi.storage.secret-key"));
	}

	@Test
	void aMissingSettingIsNamedToo() {
		this.runner.withPropertyValues("hayi.storage.access-key=   ")
			.run(context -> assertThat(context).getFailure()
				.rootCause()
				.hasMessageContaining("hayi.storage.access-key, hayi.storage.secret-key"));
	}

	@Test
	void nothingListedChecksNothing() {
		new ApplicationContextRunner().withUserConfiguration(RequiredSettings.class)
			.run(context -> assertThat(context).hasNotFailed());
	}

}

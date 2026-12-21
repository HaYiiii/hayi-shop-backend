package vn.hayi.shop.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import vn.hayi.shop.identity.application.OtpSender;

/**
 * The dev OTP sender, which writes codes to the log, exists in {@code local}, {@code test} and {@code staging} only
 * (user decision 2026-12-20, BE #195). With any other profile there is no {@link OtpSender}, so production cannot start
 * without a real SMS provider.
 */
class LogOtpSenderProfileTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(LogOtpSender.class);

	@ParameterizedTest
	@ValueSource(strings = { "local", "test", "staging" })
	void theLogSenderRunsWhereCodesMayBeRead(String profile) {
		this.runner.withPropertyValues("spring.profiles.active=" + profile)
			.run(context -> assertThat(context).hasSingleBean(OtpSender.class));
	}

	@ParameterizedTest
	@ValueSource(strings = { "prod", "production", "default" })
	void productionNeverGetsTheLogSender(String profile) {
		this.runner.withPropertyValues("spring.profiles.active=" + profile)
			.run(context -> assertThat(context).doesNotHaveBean(OtpSender.class));
	}

	@org.junit.jupiter.api.Test
	void noProfileAtAllGetsNoLogSender() {
		this.runner.run(context -> assertThat(context).doesNotHaveBean(OtpSender.class));
	}

}

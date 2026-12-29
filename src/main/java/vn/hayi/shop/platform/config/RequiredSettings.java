package vn.hayi.shop.platform.config;

import java.util.List;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Stops the start when a setting a deployment lists under {@code hayi.required-settings} is missing or blank (BE #195):
 * a variable set but empty would otherwise pass for a value, e.g. a blank S3 access key falls back to the SDK's
 * default credential chain. Local and test list nothing.
 */
@Component
class RequiredSettings implements InitializingBean {

	private final Environment environment;

	RequiredSettings(Environment environment) {
		this.environment = environment;
	}

	@Override
	public void afterPropertiesSet() {
		List<String> required = Binder.get(this.environment)
			.bind("hayi.required-settings", Bindable.listOf(String.class))
			.orElse(List.of());
		List<String> missing = required.stream()
			.filter(name -> !StringUtils.hasText(this.environment.getProperty(name)))
			.toList();
		if (!missing.isEmpty()) {
			throw new IllegalStateException("Required settings are missing or blank: " + String.join(", ", missing)
					+ " (see docs/staging.md)");
		}
	}

}

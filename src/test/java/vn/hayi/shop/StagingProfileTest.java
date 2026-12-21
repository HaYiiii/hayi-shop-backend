package vn.hayi.shop;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import vn.hayi.shop.identity.application.OtpSender;
import vn.hayi.shop.platform.security.SecurityProperties;

/**
 * The {@code staging} profile (BE #195): the application starts with every setting from environment variables (given
 * here as properties of the same names), runs Flyway and the jobs, keeps the dev OTP sender, and shows only health to
 * the deploy smoke check. The datasource itself comes from Testcontainers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.profiles.active=staging",
				// Placeholder values for what staging reads from the environment; the container gives the real DB.
				"HAYI_DB_URL=jdbc:mysql://unused:3306/unused", "HAYI_DB_USERNAME=unused", "HAYI_DB_PASSWORD=unused",
				"HAYI_SECURITY_ISSUER=https://api.staging.example.test",
				"HAYI_SECURITY_MFA_ENCRYPTION_KEY=c3RhZ2luZy10ZXN0LW9ubHktbWZhLWtleS0zMmJ5dGU=",   // test-only
				"HAYI_RATE_LIMIT_TRUSTED_PROXIES=10.0.0.0/8",
				"HAYI_STORAGE_ENDPOINT=http://storage.staging.example.test:8333",
				"HAYI_STORAGE_ACCESS_KEY=staging-test", "HAYI_STORAGE_SECRET_KEY=staging-test",
				"HAYI_STORAGE_PUBLIC_BUCKET=hayi-public-staging", "HAYI_STORAGE_PRIVATE_BUCKET=hayi-private-staging",
				"HAYI_STORAGE_PUBLIC_BASE_URL=https://img.staging.example.test",
				// The jobs would start working at once; a far delay keeps this test about the start only.
				"hayi.jobs.payment-expiry.initial-delay=1h", "hayi.jobs.payment-review-auto-cancel.initial-delay=1h" })
@Import(TestcontainersConfiguration.class)
class StagingProfileTest {

	@DynamicPropertySource
	static void signingKey(DynamicPropertyRegistry registry) throws Exception {
		// A throw-away ES256 key: staging must be given one, the ephemeral fallback is off.
		String jwk = new ECKeyGenerator(Curve.P_256).keyUse(KeyUse.SIGNATURE).keyID("staging-test").generate()
			.toJSONString();
		registry.add("HAYI_SECURITY_SIGNING_KEY", () -> jwk);
	}

	@LocalServerPort
	int port;

	@Autowired
	ApplicationContext context;

	@Autowired
	SecurityProperties security;

	@Autowired
	JdbcClient jdbc;

	@Test
	void stagingStartsFromTheEnvironmentWithTheDevOtpSender() {
		assertThat(this.context.getEnvironment().getActiveProfiles()).containsExactly("staging");
		assertThat(this.context.getBean(OtpSender.class).getClass().getSimpleName()).isEqualTo("LogOtpSender");
		assertThat(this.security.allowEphemeralKey()).isFalse();
		assertThat(this.security.requireMfa()).isTrue();
		assertThat(this.security.issuer()).isEqualTo("https://api.staging.example.test");
		assertThat(this.context.getEnvironment().getProperty("hayi.storage.private-bucket"))
			.isEqualTo("hayi-private-staging");
	}

	@Test
	void flywayAndTheJobsRun() {
		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1")
			.query(Long.class)
			.single()).isPositive();
		assertThat(this.context.getEnvironment().getProperty("hayi.jobs.enabled")).isEqualTo("true");
		assertThat(this.context.containsBean("paymentExpiryJob")).isTrue();
		assertThat(this.context.containsBean("outboxRelayScheduling")).isTrue();
	}

	@Test
	void theSmokeCheckSeesHealthAndNothingElse() throws Exception {
		HttpResponse<String> readiness = get("/actuator/health/readiness");
		assertThat(readiness.statusCode()).isEqualTo(200);
		assertThat(readiness.body()).contains("\"status\":\"UP\"").doesNotContain("components").doesNotContain("db");
		assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
		assertThat(get("/actuator/info").statusCode()).isIn(401, 403, 404);
		assertThat(get("/actuator/prometheus").statusCode()).isIn(401, 403, 404);
		assertThat(get("/actuator/modulith").statusCode()).isIn(401, 403, 404);
	}

	private HttpResponse<String> get(String path) throws Exception {
		try (HttpClient client = HttpClient.newHttpClient()) {
			return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + this.port + path)).GET().build(),
					HttpResponse.BodyHandlers.ofString());
		}
	}

}

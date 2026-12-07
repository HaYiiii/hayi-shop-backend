package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.realtime.RealtimeHub;

/**
 * BE #153: both SSE streams over a real socket, as a browser or a proxy sees them. The headers and a first line arrive
 * at once (not at the first event), and the heartbeat arrives on an idle stream. MockMvc cannot show this: it never
 * buffers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SseOverSocketTest extends CustomerOrderTestSupport {

	@LocalServerPort
	int port;

	@Autowired
	RealtimeHub hub;

	private final HttpClient http = HttpClient.newHttpClient();

	@Test
	void theCustomerStreamAnswersAtOnceAndGetsTheHeartbeat() throws Exception {
		try (InputStream stream = open("/api/customer/v1/events", "hy_c_at=" + this.customer.access())) {
			assertThat(readUntil(stream, ":connected")).contains(":connected");
			this.hub.heartbeat();
			assertThat(readUntil(stream, ":heartbeat")).contains(":heartbeat");
		}
	}

	@Test
	void theBranchStreamAnswersAtOnceAndGetsTheHeartbeat() throws Exception {
		Session manager = staffAt(this.branch, "MANAGER");
		try (InputStream stream = open("/api/backoffice/v1/branches/" + this.branch + "/events",
				"hy_b_at=" + manager.access())) {
			assertThat(readUntil(stream, ":connected")).contains(":connected");
			this.hub.heartbeat();
			assertThat(readUntil(stream, ":heartbeat")).contains(":heartbeat");
		}
	}

	/** The response headers must arrive within 5 s: before the fix none came for 40 s. */
	private InputStream open(String path, String cookie) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + this.port + path))
			.header("Accept", "text/event-stream")
			.header("Cookie", cookie)
			.GET()
			.build();
		HttpResponse<InputStream> response = this.http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
			.get(5, TimeUnit.SECONDS);
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("text/event-stream"));
		assertThat(response.headers().firstValue("X-Accel-Buffering")).hasValue("no");
		return response.body();
	}

	/** Reads what the server sent until {@code marker} shows up, within 5 s. */
	private static String readUntil(InputStream stream, String marker) throws Exception {
		return CompletableFuture.supplyAsync(() -> {
			StringBuilder seen = new StringBuilder();
			byte[] buffer = new byte[256];
			try {
				while (!seen.toString().contains(marker)) {
					int read = stream.read(buffer);
					if (read < 0) {
						break;
					}
					seen.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
				}
			}
			catch (java.io.IOException ex) {
				throw new IllegalStateException(ex);
			}
			return seen.toString();
		}).get(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS);
	}

}

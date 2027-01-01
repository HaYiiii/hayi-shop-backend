package vn.hayi.shop.platform.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.yaml.snakeyaml.Yaml;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;

/**
 * Shared request-shape guards (BE #247; API README §Tiền, §5 Phân trang, §6): an integer field (money is integer VND)
 * refuses a number with a fraction instead of truncating it, naming the field; and every offset-paged endpoint, as
 * the specs declare them, answers an out-of-range {@code page} or {@code size} with {@code 400}, never {@code 500}.
 * The endpoints come from the specs, so a new offset-paged endpoint is covered without touching this test.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
class ApiInputGuardsTest {

	static final int MAX_PAGE = 10000;

	static final int MAX_SIZE = 100;

	private static final Path SPECS = Path.of("api-spec");

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	BackofficeAuth auth;

	Session owner;

	String branchId;

	@BeforeEach
	void setUp() throws Exception {
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.owner = this.fixtures.openSteppedUpSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		String code = "T-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi test", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(code)), this.owner, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		this.branchId = JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	@Test
	void aNumberWithAFractionInAnIntegerFieldIsRefusedNamingTheField() throws Exception {
		for (String value : List.of("1.9", "1.0", "1.5e0", "5000.0")) {
			MockHttpServletResponse refused = replaceQr(value);
			assertThat(refused.getStatus()).as(value + ": " + refused.getContentAsString()).isEqualTo(400);
			assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.code")).isEqualTo("VALIDATION_FAILED");
			assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.errors[*].field"))
				.containsExactly("deposit.value");
			assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.errors[*].code"))
				.containsExactly("INVALID_TYPE");
		}
		MockHttpServletResponse saved = replaceQr("5000");
		assertThat(saved.getStatus()).as("an integer still works: " + saved.getContentAsString()).isEqualTo(200);
	}

	@Test
	void everyOffsetPagedEndpointDeclaresBoundsInItsSpec() throws IOException {
		List<String> problems = new ArrayList<>();
		for (Path spec : specs()) {
			for (Paging paging : offsetPaged(spec)) {
				if (!Integer.valueOf(0).equals(paging.page().get("minimum"))
						|| !(paging.page().get("maximum") instanceof Integer max && max <= MAX_PAGE)) {
					problems.add(spec + " " + paging.path() + ": page needs minimum 0 and maximum <= " + MAX_PAGE);
				}
				if (paging.size() == null
						|| !(paging.size().get("maximum") instanceof Integer max && max <= MAX_SIZE)) {
					problems.add(spec + " " + paging.path() + ": size needs maximum <= " + MAX_SIZE);
				}
			}
		}
		assertThat(problems).isEmpty();
	}

	@Test
	void everyOffsetPagedEndpointAnswersAnOutOfRangePageOrSizeWith400() throws Exception {
		List<Paging> endpoints = offsetPaged(SPECS.resolve("backoffice-v1.yaml"));
		assertThat(endpoints).as("the specs have offset-paged endpoints").isNotEmpty();
		for (Paging paging : endpoints) {
			// Another path parameter gets an unknown id: the bounds are checked before it is looked up.
			boolean unknownParent = paging.path().matches(".*\\{(?!branchId\\}).*");
			String url = "/api/backoffice/v1"
					+ paging.path().replace("{branchId}", this.branchId).replaceAll("\\{[^}]+\\}",
							UUID.randomUUID().toString());
			for (String query : List.of("page=2147483647", "page=" + (MAX_PAGE + 1), "page=-1", "size=101", "size=0")) {
				MockHttpServletResponse response = this.auth.perform(get(url + "?" + query), this.owner, false);
				assertThat(response.getStatus()).as(url + "?" + query + ": " + response.getContentAsString())
					.isEqualTo(400);
				assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo("VALIDATION_FAILED");
			}
			MockHttpServletResponse last = this.auth.perform(get(url + "?page=" + MAX_PAGE + "&size=" + MAX_SIZE),
					this.owner, false);
			assertThat(last.getStatus()).as(url + " at the last page: " + last.getContentAsString())
				.isEqualTo(unknownParent ? 404 : 200);
		}
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private record Paging(String path, Map<String, Object> page, Map<String, Object> size) {
	}

	private MockHttpServletResponse replaceQr(String depositValue) throws Exception {
		return this.auth.perform(put("/api/backoffice/v1/branches/" + this.branchId
				+ "/payment-method-configs/MANUAL_QR_TRANSFER").header("If-Match", "\"v0\"")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"isEnabled": true, "prepaymentRequirement": "PARTIAL_PREPAYMENT_REQUIRED",
					 "deposit": {"type": "PERCENTAGE", "value": %s}, "dueMinutes": 15, "reviewGraceMinutes": 60,
					 "transactionTtlMinutes": 30,
					 "qrReceiver": {"bankCode": "VCB", "accountNo": "0123456789", "accountName": "NGUYEN VAN A"}}
					""".formatted(depositValue)), this.owner, true);
	}

	private static List<Path> specs() throws IOException {
		try (var files = Files.list(SPECS)) {
			return files.filter(file -> file.toString().endsWith("-v1.yaml")).sorted().toList();
		}
	}

	/** The GET operations with a {@code page} query parameter, and the schemas of their {@code page} and {@code size}. */
	@SuppressWarnings("unchecked")
	private static List<Paging> offsetPaged(Path spec) throws IOException {
		Map<String, Object> root;
		try (InputStream in = Files.newInputStream(spec)) {
			root = new Yaml().load(in);
		}
		Map<String, Object> components = (Map<String, Object>) root.getOrDefault("components", Map.of());
		Map<String, Object> shared = (Map<String, Object>) components.getOrDefault("parameters", Map.of());
		List<Paging> found = new ArrayList<>();
		Map<String, Object> paths = (Map<String, Object>) root.get("paths");
		paths.forEach((path, item) -> {
			Map<String, Object> get = (Map<String, Object>) ((Map<String, Object>) item).get("get");
			if (get == null) {
				return;
			}
			Map<String, Object> page = null;
			Map<String, Object> size = null;
			for (Object raw : (List<Object>) get.getOrDefault("parameters", List.of())) {
				Map<String, Object> parameter = (Map<String, Object>) raw;
				Object ref = parameter.get("$ref");
				if (ref instanceof String local && local.startsWith("#/components/parameters/")) {
					parameter = (Map<String, Object>) shared.get(local.substring("#/components/parameters/".length()));
				}
				if (parameter == null || !"query".equals(parameter.get("in"))) {
					continue;
				}
				if ("page".equals(parameter.get("name"))) {
					page = (Map<String, Object>) parameter.get("schema");
				}
				else if ("size".equals(parameter.get("name"))) {
					size = (Map<String, Object>) parameter.get("schema");
				}
			}
			if (page != null) {
				found.add(new Paging(path, page, size));
			}
		});
		return found;
	}

}

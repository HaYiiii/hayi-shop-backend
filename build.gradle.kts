import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
	java
	alias(libs.plugins.spring.boot)
	alias(libs.plugins.spring.dependency.management)
	alias(libs.plugins.openapi.generator)
}

group = "vn.hayi"
version = "0.0.1-SNAPSHOT"
description = "HaYi Shop backend - Spring Boot modular monolith"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(25)
	}
}

repositories {
	mavenCentral()
}

dependencyManagement {
	imports {
		mavenBom(libs.spring.modulith.bom.get().toString())
	}
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("org.flywaydb:flyway-mysql")
	implementation("org.springframework.modulith:spring-modulith-starter-core")
	implementation(libs.uuid.creator)
	implementation(libs.shedlock.spring)
	implementation(libs.shedlock.jdbc)
	implementation(libs.bouncycastle.prov)
	implementation(libs.zxing.core)
	implementation("com.github.ben-manes.caffeine:caffeine") // version from the Boot BOM
	implementation(platform(libs.awssdk.bom))
	implementation("software.amazon.awssdk:s3") { // S3Client + S3Presigner (Decision AF4)
		// S3ObjectStore sets the url-connection client explicitly; the default HTTP clients are not needed
		exclude(group = "software.amazon.awssdk", module = "apache-client")
		exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
	}
	implementation("software.amazon.awssdk:url-connection-client")

	runtimeOnly("com.mysql:mysql-connector-j")
	runtimeOnly("org.springframework.modulith:spring-modulith-actuator")
	developmentOnly("org.springframework.boot:spring-boot-docker-compose")
	annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")

	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
	testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-test")
	testImplementation("org.springframework.boot:spring-boot-testcontainers")
	testImplementation("org.springframework.modulith:spring-modulith-starter-test")
	testImplementation("org.testcontainers:testcontainers-junit-jupiter")
	testImplementation("org.testcontainers:testcontainers-mysql")
	testImplementation(libs.archunit.junit5)
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Design-first OpenAPI (SOURCE-STRUCTURE §2.8): one interface + model set per surface, generated into build/ and
// never committed. Controllers implement the generated interfaces, so drifting from the spec fails compilation.
val openApiSurfaces = listOf("backoffice", "customer", "public")
val openApiOutput = layout.buildDirectory.dir("generated/openapi")

val openApiGenerateTasks = openApiSurfaces.map { surface ->
	tasks.register<GenerateTask>("openApiGenerate${surface.replaceFirstChar(Char::uppercase)}") {
		group = "openapi"
		generatorName = "spring"
		inputSpec = layout.projectDirectory.file("api-spec/$surface-v1.yaml")
		outputDir = openApiOutput.map { it.dir(surface) }
		// `public` is a Java keyword, so that surface's package is `publicapi`.
		val pkg = if (surface == "public") "publicapi" else surface
		apiPackage = "vn.hayi.shop.platform.web.spec.$pkg.api"
		modelPackage = "vn.hayi.shop.platform.web.spec.$pkg.model"
		modelNameSuffix = "Dto"
		cleanupOutput = true
		configOptions = mapOf(
			"useSpringBoot4" to "true",
			"useJackson3" to "true",
			"interfaceOnly" to "true",
			"skipDefaultInterface" to "true",
			"useTags" to "true",
			"useResponseEntity" to "true",
			"openApiNullable" to "false",
			"documentationProvider" to "none",
			"annotationLibrary" to "none",
			"requestMappingMode" to "api_interface",
			"hideGenerationTimestamp" to "true",
			"sourceFolder" to "src/main/java",
		)
		globalProperties = mapOf("apis" to "", "models" to "", "supportingFiles" to "false")
		// Merge Patch bodies (API README §3) must tell a missing key from null, which a generated DTO cannot.
		schemaMappings = mapOf(
			"BranchPatch" to "tools.jackson.databind.JsonNode",
			"CartItemPatch" to "tools.jackson.databind.JsonNode",
			"CategoryPatch" to "tools.jackson.databind.JsonNode",
			"CollectionPatch" to "tools.jackson.databind.JsonNode",
			"CustomerProfilePatch" to "tools.jackson.databind.JsonNode",
			"ExpensePatch" to "tools.jackson.databind.JsonNode",
			"PromotionPatch" to "tools.jackson.databind.JsonNode",
			"TagPatch" to "tools.jackson.databind.JsonNode",
			"OptionGroupPatch" to "tools.jackson.databind.JsonNode",
			"OptionItemPatch" to "tools.jackson.databind.JsonNode",
			"ProductPatch" to "tools.jackson.databind.JsonNode",
			"ProductVariantPatch" to "tools.jackson.databind.JsonNode",
			"ProductImagePatch" to "tools.jackson.databind.JsonNode",
		)
	}
}

sourceSets {
	main {
		java {
			openApiSurfaces.forEach { surface -> srcDir(openApiOutput.map { it.dir("$surface/src/main/java") }) }
		}
	}
}

tasks.compileJava {
	dependsOn(openApiGenerateTasks)
}

tasks.withType<JavaCompile> {
	options.compilerArgs.add("-parameters")
}

// Local dev only: a throw-away JWT signing key, so sessions end on restart. Real environments set
// HAYI_SECURITY_SIGNING_KEY (API 01-security §4) and HAYI_SECURITY_MFA_ENCRYPTION_KEY (Decision L3). The MFA key below
// is a fixed, public dev value so enrolled TOTP secrets survive a restart; never use it anywhere else.
tasks.bootRun {
	// `local` enables the dev OTP sender that logs codes (Decision AN6); never active anywhere else.
	systemProperty("spring.profiles.active", "local")
	systemProperty("hayi.security.allow-ephemeral-key", "true")
	systemProperty("hayi.security.mfa-encryption-key", "ZGV2LW9ubHktbWZhLWtleS1ub3QtYS1zZWNyZXQhISE=")
}

tasks.withType<Test> {
	useJUnitPlatform()
	// Run tests in the operational zone, not the runner's (GitHub runners are UTC): a mapping that shifts wall-clock
	// TIME columns by the JVM offset only shows up off UTC (PR #50 review).
	systemProperty("user.timezone", "Asia/Ho_Chi_Minh")
	// Every distinct test context keeps its own Spring context, pool and MySQL container cached; with ~30 of them the
	// default heap (1/4 of RAM, 512 MB on CI runners) ran out (review of PR #131). Cap the cache, raise the heap.
	maxHeapSize = "2g"
	systemProperty("spring.test.context.cache.maxSize", "16")
}

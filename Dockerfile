# syntax=docker/dockerfile:1
# Production image of the backend (BE #194). Build: docker build -t hayi-shop-backend .
# No secrets are baked in: every credential comes from the environment at run time (README "Container image").

# --- build: Gradle with JDK 25 ------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace

# Wrapper and build scripts first, so the dependency download is cached while only sources change.
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet dependencies > /dev/null

# The OpenAPI generator reads api-spec/ (design-first); tests run in CI, not here.
COPY api-spec api-spec
COPY src/main src/main
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet bootJar \
    && find build/libs -name '*.jar' ! -name '*-plain.jar' -exec cp {} app.jar \; \
    && java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# --- run: slim JRE 25, layered jar, non-root ----------------------------------------------------------------------
FROM eclipse-temurin:25-jre
ENV TZ=UTC
RUN groupadd --system hayi && useradd --system --gid hayi --no-create-home --shell /usr/sbin/nologin hayi
WORKDIR /app

# Least changing layer first, so a code change only replaces the last one.
COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./

USER hayi
EXPOSE 8080
# The container's memory limit sizes the heap; UTC like the database and Jackson (CLAUDE.md: instants in UTC).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Duser.timezone=UTC", "org.springframework.boot.loader.launch.JarLauncher"]

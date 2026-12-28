### Build stage
# Ubuntu-based Temurin tags (not -alpine) are published multi-arch
# (linux/amd64 + linux/arm64). The -alpine variants are amd64-only, which
# breaks `docker build`/`pull` on Apple Silicon. bash ships in these images,
# so no extra install is needed.
# Both base images are pinned to the multi-arch index digest; Dependabot
# (docker ecosystem) raises the bump PRs.
FROM eclipse-temurin:17-jdk@sha256:1d0ac6d98a063ae0e3971141faa815077dbf7a76aff7759fd1123d7256307ca9 AS builder
WORKDIR /app

# Copy build manifests first so dependency layers cache across source changes.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN chmod +x mvnw

# Copy source after manifests so source changes don't bust the dep cache layer.
# lombok.config makes @Jacksonized emit Jackson 3 annotations.
COPY lombok.config ./
COPY src src

# Build with a persistent BuildKit cache for /root/.m2/repository
# (dependencies are downloaded once, reused across builds). All dependencies
# are public (Maven Central), so no credentials are needed.
RUN --mount=type=cache,target=/root/.m2/repository \
    ./mvnw clean install -DskipTests -B

### Runtime stage
FROM eclipse-temurin:17-jre@sha256:7b3f930567d8ba7b2abb76dda6a57a4ee8d626e561358e59913dd10a86284acf AS runtime
WORKDIR /app

# Unprivileged runtime user. The app writes nothing under /app; Tomcat's work files go to /tmp.
RUN groupadd --system app && useradd --system --gid app --no-create-home --shell /usr/sbin/nologin app

ENV SPRING_PROFILES_ACTIVE=production

COPY --from=builder /app/target/ismd-tool-backend-*.jar app.jar

# Application Insights Java agent — baked in but NOT activated here on purpose.
# Activation is a runtime toggle: Terraform sets
# JAVA_TOOL_OPTIONS=-javaagent:/app/applicationinsights-agent.jar per env
# (enable_app_insights_agent), so one image serves all envs and telemetry can be
# flipped on/off without a rebuild. The agent reads APPLICATIONINSIGHTS_CONNECTION_STRING
# (injected by TF) for its destination. The checksum must change with the version.
# ADD from a URL writes the file as root with mode 600; --chmod lets the unprivileged `app` user read it.
ADD --chmod=644 --checksum=sha256:a9b07058abd6520b8a5c9d94602d9e8003212beb6bce99777780fa08a958097a \
    https://github.com/microsoft/ApplicationInsights-Java/releases/download/3.7.11/applicationinsights-agent-3.7.11.jar /app/applicationinsights-agent.jar

LABEL org.opencontainers.image.title="ISMD Tool Backend"

USER app

EXPOSE 8080
# The JVM's default max heap is 25% of the container memory (256 MB of 1 GiB). 70% leaves the rest for
# metaspace, thread stacks, direct buffers and the App Insights agent. On OutOfMemoryError the JVM exits,
# so the platform restarts the container instead of it running on in a broken state.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

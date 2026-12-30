# Build the exact same Gradle wrapper/JDK as CI (issue #120).
FROM eclipse-temurin:21-jdk AS builder

WORKDIR /app
COPY gradlew build.gradle.kts settings.gradle.kts ./
COPY gradle ./gradle
RUN chmod +x gradlew

COPY src ./src
COPY db ./db
RUN ./gradlew --no-daemon shadowJar -x flywayMigrate -x generateJooq

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends wget ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
RUN groupadd -r appgroup && useradd -r -g appgroup appuser
USER appuser
COPY --from=builder --chown=appuser:appgroup /app/build/libs/*-all.jar app.jar
COPY --from=builder --chown=appuser:appgroup /app/db ./db

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
 CMD wget -qO- "http://127.0.0.1:${PORT:-8080}/health" > /dev/null || exit 1
EXPOSE 8080
# APP_RUNTIME_MODE selects HTTP API, private worker, migration-only Job or legacy.
ENTRYPOINT ["java", "-jar", "app.jar"]

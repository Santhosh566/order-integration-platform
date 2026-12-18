# Backend image: the Spring Boot + Camel API on port 9091 (the web app has its own image).
#
#   docker build -t order-platform-backend .
#
# Secrets are not in the image. Give them at run time, either as environment variables
# (ORDERS_STORAGE_ACCESS_KEY, ORDERS_STORAGE_SECRET_KEY, SPRING_DATASOURCE_PASSWORD, ...) or by
# mounting the local settings file:  -v ./config:/app/config:ro

# ---- build: compile and package the jar ---------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# The pom first, so dependencies are cached until it changes
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:resolve-plugins dependency:resolve || true

COPY src ./src
# Integration tests need Docker (Testcontainers), so they run in CI, not inside the image build
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests package

# Split the jar into layers: dependencies change rarely, application classes often
RUN java -Djarmode=tools -jar target/order-integration-platform-*.jar \
        extract --layers --launcher --destination /build/extracted

# ---- run: JRE only, non-root ------------------------------------------------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app

RUN useradd --system --uid 10001 --home-dir /app app

# Read-only for the app user: files stay owned by root (setting the owner with chown -R would copy
# every jar into a new layer and double the image size)
COPY --from=build /build/extracted/dependencies/ ./
COPY --from=build /build/extracted/spring-boot-loader/ ./
COPY --from=build /build/extracted/snapshot-dependencies/ ./
COPY --from=build /build/extracted/application/ ./

# India PIN code directory (places, coordinates) used for delivery estimates
COPY pincode/ ./pincode/

# Only these folders are written to: partner file inbox and generated invoices (mount volumes to keep them)
RUN mkdir -p data/inbox data/invoices config && chown -R app:app data

USER app

ENV ORDERS_PIN_DIRECTORY_FILE=pincode/5c2f62fe-5afa-4119-a499-fec9d604d5bd.csv \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

EXPOSE 9091
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]

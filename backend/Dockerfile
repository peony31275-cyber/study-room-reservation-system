# The Spring Boot backend as a container image (Phase 4, Step 20).
#
# Two stages: a JDK builds the jar with the project's Maven Wrapper, and a JRE alone runs it. The
# runtime image holds no Maven, no sources, no build cache and no secrets. Every setting (the database,
# the JWT key, Redis) comes from the environment when the container starts: see deploy/compose.yaml.
#
# The base images are pinned by version and by digest, so a rebuild uses exactly the same ones until
# these lines change. To update one, change the tag and look up its digest:
#   docker buildx imagetools inspect eclipse-temurin:<tag>
#
# Build from the repository root:  docker build -t studyroom-backend backend
# The tests don't run here, since they need Docker for Testcontainers: CI runs ./mvnw verify for that.

FROM eclipse-temurin:21.0.13_9-jdk-alpine-3.24@sha256:82801f9dcdcbad5a05082aba8c86d1da5b72ccb498e71318b1f91b5a477887b3 AS build
WORKDIR /workspace

# The Maven distribution the wrapper downloads (and checks against its SHA-256) and the dependencies go
# to a BuildKit cache mount: reused by the next build on this machine, never part of an image.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/main/ src/main/
RUN --mount=type=cache,target=/root/.m2 \
    sh mvnw --batch-mode --no-transfer-progress -Dmaven.test.skip=true package

# Spring Boot's layered layout: the dependencies, which rarely change, apart from the application's
# own classes, each copied as its own layer below, so a code change ships only a small layer.
RUN java -Djarmode=tools -jar target/study-room-reservation-*.jar \
        extract --layers --application-filename application.jar --destination extracted


FROM eclipse-temurin:21.0.13_9-jre-alpine-3.24@sha256:ac05c3c42b7c2f1a52c9bd52f01041fa1958231b15ebeae7420429cbc5baf474

LABEL org.opencontainers.image.title="studyroom-backend" \
      org.opencontainers.image.description="Study Room Reservation System: the Spring Boot API"

# An unprivileged system account: no password, no shell, no home. The application's files stay owned
# by root, so the process can read them but never change them.
RUN addgroup -S -g 10001 studyroom \
    && adduser -S -D -H -u 10001 -G studyroom -s /sbin/nologin studyroom

WORKDIR /app
COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./

USER 10001:10001
EXPOSE 8080

# The JVM is the container's main process (exec form, no shell in between), so Docker's SIGTERM reaches
# it directly and Spring Boot shuts down gracefully: it stops accepting requests, lets those in
# progress finish (server.shutdown=graceful, Boot's default, up to 30 s per phase) and waits for the
# scheduled lifecycle job. The heap may use three quarters of the container's memory limit, and an
# OutOfMemoryError ends the process, so that the restart policy starts a clean one.
# More JVM options: JAVA_TOOL_OPTIONS in the environment.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/application.jar"]

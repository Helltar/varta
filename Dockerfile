# base images are pinned by digest, which dependabot refreshes: a tag can be rebuilt between two
# builds of the same release, a digest cannot
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS builder

WORKDIR /app

RUN jlink \
      --add-modules java.base,java.logging,java.naming,java.net.http,java.xml,jdk.crypto.ec \
      --strip-debug --no-header-files --no-man-pages --compress=zip-6 \
      --output /javaruntime

# the wrapper, not a gradle of the image's own: the version gradle-wrapper.properties names is the one
# every build runs on, this one included
COPY gradlew build.gradle.kts gradle.properties settings.gradle.kts ./
COPY gradle ./gradle

RUN ./gradlew --no-daemon shadowJar

COPY src ./src
RUN ./gradlew --no-daemon shadowJar


FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

WORKDIR /app

ENV JAVA_HOME=/opt/java
ENV PATH="$JAVA_HOME/bin:$PATH"

RUN adduser -u 10001 -D -H -s /sbin/nologin varta
USER varta

COPY --from=builder /javaruntime $JAVA_HOME
COPY --from=builder /app/build/libs/*-all.jar varta.jar

HEALTHCHECK --interval=60s --timeout=5s --start-period=120s --retries=3 \
    CMD file="${HEARTBEAT_FILE:-/tmp/health}"; test -f "$file" || exit 1; \
        age=$(( $(date +%s) - $(stat -c %Y "$file") )); \
        test "$age" -ge 0 && test "$age" -lt "${HEALTH_STALE_SECONDS:-600}"

ENTRYPOINT ["java", "-Dkotlin-logging.logStartupMessage=false", "-jar", "varta.jar"]

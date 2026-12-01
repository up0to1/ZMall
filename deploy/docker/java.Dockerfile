ARG MAVEN_IMAGE=maven:3.9.9-eclipse-temurin-11
ARG JAVA_IMAGE=eclipse-temurin:11.0.26_4-jre-jammy
FROM ${MAVEN_IMAGE} AS build
WORKDIR /build
COPY zmall/ ./
COPY deploy/build-resources/ ./
COPY deploy/docker/HealthProbe.java /tmp/HealthProbe.java
ARG MODULE
RUN --mount=type=cache,target=/root/.m2 mvn -B -pl ${MODULE} -am -DskipTests package \
    && cp ${MODULE}/target/${MODULE}.jar /tmp/app.jar \
    && mkdir /tmp/probe && javac --release 11 -d /tmp/probe /tmp/HealthProbe.java \
    && ! jar tf /tmp/app.jar | grep -Ei '\.(jks|p12|pem|key)$'
FROM ${JAVA_IMAGE}
RUN groupadd --gid 10001 zmall && useradd --uid 10001 --gid 10001 --no-create-home zmall \
    && mkdir -p /app /srv/uploads && chown -R 10001:10001 /app /srv/uploads
WORKDIR /app
COPY --from=build /tmp/app.jar /app/app.jar
COPY --from=build /tmp/probe /opt/probe
COPY deploy/docker/java-entrypoint.sh /app/entrypoint.sh
USER 10001:10001
ENTRYPOINT ["sh", "/app/entrypoint.sh"]

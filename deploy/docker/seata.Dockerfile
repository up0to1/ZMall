ARG MAVEN_IMAGE=maven:3.9.9-eclipse-temurin-11
ARG SEATA_IMAGE=seataio/seata-server:1.5.2
FROM ${MAVEN_IMAGE} AS probe
COPY docker/TcpProbe.java /tmp/TcpProbe.java
RUN mkdir /tmp/probe && javac --release 8 -d /tmp/probe /tmp/TcpProbe.java
FROM ${SEATA_IMAGE}
COPY --from=probe /tmp/probe /opt/probe

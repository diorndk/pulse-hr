# Multi-stage Dockerfile for PulseHR (Non-Root Hardened Container)

FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B package -DskipTests

FROM eclipse-temurin:21-jdk-alpine
WORKDIR /app

RUN apk add --no-cache curl \
    && addgroup -S pulsehr \
    && adduser -S pulsehr -G pulsehr \
    && mkdir -p /logs \
    && chown -R pulsehr:pulsehr /app /logs

COPY --chown=pulsehr:pulsehr --from=builder /build/target/pulse-hr-*.jar /app/app.jar

USER pulsehr

ENV JAVA_OPTS="-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=70.0 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -Xlog:gc*:file=/logs/gc.log:time,uptime,level,tags:filecount=3,filesize=10m"

EXPOSE 8080 8090

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]

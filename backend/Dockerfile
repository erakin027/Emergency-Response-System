
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /build

COPY pom.xml .
COPY src ./src

RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre

WORKDIR /app

RUN groupadd --system appgroup \
    && useradd --system --gid appgroup appuser

COPY --from=build --chown=appuser:appgroup \
    /build/target/emergency-response.jar app.jar

USER appuser

EXPOSE 8000

ENTRYPOINT ["java", "-jar", "/app/app.jar"]

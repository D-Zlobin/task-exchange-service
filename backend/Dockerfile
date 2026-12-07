# syntax=docker/dockerfile:1

# ---- Сборочный этап: JDK + Maven Wrapper, только backend ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /build

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./

COPY src/ src/
# Testcontainers требует Docker API, недоступный внутри Docker build. Тесты
# компилируются здесь и выполняются стандартным ./mvnw clean verify на хосте.
RUN ./mvnw -B -DskipTests clean package

# ---- Контейнерный этап: JRE только с собранным jar ----
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

RUN groupadd --system app && useradd --system --gid app --home-dir /app app
USER app

COPY --from=build /build/target/backend-0.0.1-SNAPSHOT.jar app.jar

EXPOSE 8080
ENV SPRING_PROFILES_ACTIVE=docker

ENTRYPOINT ["java", "-jar", "app.jar"]

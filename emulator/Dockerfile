# syntax=docker/dockerfile:1

# Stage 1: сборка консоли владельца (emulator/management-ui, пакет WP-00-05).
FROM node:22-alpine AS console-build
WORKDIR /console
COPY management-ui/package.json management-ui/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY management-ui/ ./
RUN npm run build

# Stage 2: сборка эмулятора (Java 21, Spring Boot 3, Maven Wrapper).
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml mvnw ./
COPY .mvn ./.mvn
COPY src ./src
# Базовый образ maven задаёт MAVEN_CONFIG=/root/.m2; при docker build entrypoint,
# отменяющий эту переменную, не выполняется, а mvnw передаёт её Maven как фазу.
# Поэтому для wrapper-а переменная очищается явно. Testcontainers выполняется
# стандартным ./mvnw clean verify на хосте: в Docker build нет Docker API.
RUN MAVEN_CONFIG= ./mvnw -B -DskipTests clean package

# Stage 3: runtime-образ эмулятора со статической консолью в /app/console.
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S secreate && adduser -S secreate -G secreate
WORKDIR /app
COPY --from=build /workspace/target/*.jar ./app.jar
COPY --from=console-build /console/dist ./console
ENV SPRING_PROFILES_ACTIVE=docker
EXPOSE 8080
USER secreate
HEALTHCHECK --interval=30s --timeout=3s --start-period=25s --retries=3 \
    CMD wget -q -O /dev/null http://localhost:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]

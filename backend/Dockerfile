# kit 3D đi kèm image backend (phục vụ ở /kit): đổi kit thì build + deploy lại backend
ARG KIT_IMAGE=ghcr.io/philconal/vo-kit:latest
FROM --platform=linux/amd64 ${KIT_IMAGE} AS kit

FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=kit /srv/kit /app/kit
COPY --from=build /src/target/backend-*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

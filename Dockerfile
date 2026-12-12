# syntax=docker/dockerfile:1
# One image with the three jars (balancer, backend, loadgen); docker-compose.yml picks the jar per service.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
COPY common/pom.xml common/
COPY balancer/pom.xml balancer/
COPY backend/pom.xml backend/
COPY loadgen/pom.xml loadgen/
COPY common/src common/src
COPY balancer/src balancer/src
COPY backend/src backend/src
COPY loadgen/src loadgen/src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/balancer/target/balancer.jar /src/backend/target/backend.jar /src/loadgen/target/loadgen.jar ./
COPY config/lb-docker.json config/lb-docker.json
ENTRYPOINT ["java", "-jar"]
CMD ["balancer.jar", "--config", "config/lb-docker.json"]

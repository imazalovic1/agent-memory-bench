# One Dockerfile for both modules:
#   docker build --build-arg MODULE=agent-service    -t memorybench/agent-service:dev .
#   docker build --build-arg MODULE=benchmark-runner -t memorybench/benchmark-runner:dev .

FROM maven:3.9-eclipse-temurin-21 AS build
ARG MODULE
WORKDIR /src
COPY pom.xml .
COPY agent-service/pom.xml agent-service/
COPY benchmark-runner/pom.xml benchmark-runner/
COPY dashboard/pom.xml dashboard/
# Cache dependencies in their own layer
RUN mvn -q -B -pl ${MODULE} -am dependency:go-offline
COPY agent-service/src agent-service/src
COPY benchmark-runner/src benchmark-runner/src
COPY dashboard/src dashboard/src
RUN mvn -q -B -pl ${MODULE} -am -DskipTests package \
 && cp ${MODULE}/target/${MODULE}-*.jar /src/app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 10001 app
COPY --from=build /src/app.jar app.jar
USER 10001
# Respect the container memory limit set in Kubernetes
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

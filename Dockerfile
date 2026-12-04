FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q -B -Daether.connector.http.retryHandler.count=5 -Daether.connector.http.retryHandler.interval=10000 dependency:go-offline
COPY src src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 1001 --no-create-home app
USER app
WORKDIR /app
COPY --from=build /build/target/bank-transfer.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]

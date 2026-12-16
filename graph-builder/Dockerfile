FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY settings.xml /root/.m2/settings.xml
COPY . .
RUN mvn -B -pl graph-builder-server -am -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/graph-builder-server/target/graph-builder-server-*.jar app.jar
ENV DATA_DIR=/data PORT=18090
RUN mkdir -p /data
EXPOSE 18090
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]

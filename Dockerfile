FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/torrentizer-1.0.jar /app/torrentizer.jar
EXPOSE 8080
VOLUME ["/data", "/downloads", "/completed"]
ENTRYPOINT ["java", "-jar", "/app/torrentizer.jar", "--serve"]

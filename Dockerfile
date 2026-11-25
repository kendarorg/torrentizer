FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
ARG TARGETARCH
# yt-dlp (standalone build) + ffmpeg for merging streams. The app can reinstall a newer portable yt-dlp into /data from the UI.
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates ffmpeg \
 && rm -rf /var/lib/apt/lists/* \
 && case "$TARGETARCH" in arm64) A=yt-dlp_linux_aarch64;; *) A=yt-dlp_linux;; esac \
 && curl -fsSL -o /usr/local/bin/yt-dlp "https://github.com/yt-dlp/yt-dlp/releases/latest/download/$A" \
 && chmod 755 /usr/local/bin/yt-dlp
WORKDIR /app
COPY --from=build /build/target/torrentizer-1.0.jar /app/torrentizer.jar
EXPOSE 8080
VOLUME ["/data", "/downloads", "/completed"]
ENTRYPOINT ["java", "-jar", "/app/torrentizer.jar", "--serve"]

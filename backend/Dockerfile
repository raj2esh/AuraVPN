# UNVERIFIED: not built here (no Docker access on the build host).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon :control-plane:installDist
FROM eclipse-temurin:21-jre
RUN useradd -r -u 10001 aura
COPY --from=build /src/control-plane/build/install/control-plane /opt/control-plane
USER aura
EXPOSE 8080
ENTRYPOINT ["/opt/control-plane/bin/control-plane"]

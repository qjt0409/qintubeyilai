# Java 25: PipePipeExtractor requires a 25 toolchain, adapter will need it.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY src ./src
RUN mkdir -p out && javac -encoding UTF-8 -d out $(find src -name '*.java')

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /app/out ./out
ENV SABR_HOST=0.0.0.0 SABR_PORT=18765 SABR_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 18765
ENTRYPOINT ["java", "-cp", "out", "com.qjt0409.sabrgateway.Main"]

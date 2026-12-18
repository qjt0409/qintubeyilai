# Full adapter image: gateway core + PipePipeExtractor (pinned) +
# resident Node minter/decoder + chrome-headless-shell + ffmpeg.
# The previous core-only image returned 501 ENGINE_NOT_WIRED; this one
# runs AdapterMain with all four capabilities wired.
#
# NOTE: the build fetches PipePipeClient's LocalDomPoTokenProvider.kt
# (pinned commit) into the image so the minter can read the two token
# keys from it, exactly like PIPEPIPE_PROVIDER_KT locally. Those keys
# are public in the upstream source, but do not publish this image to
# a public registry; override with SABR_GOOGLE_API_KEY /
# SABR_REQUEST_KEY env if you prefer to supply your own.

ARG PIPEPIPE_EXTRACTOR_COMMIT=58b8f9469401c3c0c3e11ce3510da6ab9f494d7d
ARG PIPEPIPE_CLIENT_COMMIT=6a56da4d9437e78c22cbe0ca8f1850f889ecf6ed
ARG CHROME_HEADLESS_SHELL_VERSION=159.0.8154.112

# ---------- build ----------
FROM eclipse-temurin:25-jdk AS build
ARG PIPEPIPE_EXTRACTOR_COMMIT
ARG PIPEPIPE_CLIENT_COMMIT
RUN apt-get update \
 && apt-get install -y --no-install-recommends git curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY src ./src
COPY adapter-pipepipe ./adapter-pipepipe
COPY run-adapter.sh ./run-adapter.sh
# Pinned extractor checkout (GPL-3; source kept in the image below).
RUN git clone --filter=blob:none \
      https://github.com/InfinityLoop1308/PipePipeExtractor.git \
      /opt/PipePipeExtractor \
 && git -C /opt/PipePipeExtractor checkout --detach \
      "$PIPEPIPE_EXTRACTOR_COMMIT" \
 && rm -rf /opt/PipePipeExtractor/.git
RUN mkdir -p /opt/pipepipe \
 && curl -sfL -o /opt/pipepipe/LocalDomPoTokenProvider.kt \
      "https://raw.githubusercontent.com/InfinityLoop1308/PipePipeClient/${PIPEPIPE_CLIENT_COMMIT}/app/src/main/java/org/schabi/newpipe/youtube/LocalDomPoTokenProvider.kt"
RUN PIPEPIPE_EXTRACTOR_DIR=/opt/PipePipeExtractor \
    JAVA_HOME=/opt/java/openjdk \
    bash adapter-pipepipe/build-adapter.sh \
 && rm -f adapter-pipepipe/libs/wire-compiler.jar

# ---------- runtime ----------
FROM debian:bookworm-slim
ARG CHROME_HEADLESS_SHELL_VERSION
# JRE + Node copied from their official images (same glibc family).
COPY --from=eclipse-temurin:25-jre /opt/java/openjdk /opt/java/openjdk
COPY --from=node:22-bookworm-slim /usr/local/bin/node /usr/local/bin/node
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates curl unzip ffmpeg fonts-liberation \
      libnss3 libnspr4 libatk1.0-0 libatk-bridge2.0-0 libatspi2.0-0 \
      libcups2 libdbus-1-3 libdrm2 libxkbcommon0 libxcomposite1 \
      libxdamage1 libxext6 libxfixes3 libxrandr2 libgbm1 libasound2 \
      libpango-1.0-0 libcairo2 \
 && curl -sfL -o /tmp/chrome-headless-shell.zip \
      "https://storage.googleapis.com/chrome-for-testing-public/${CHROME_HEADLESS_SHELL_VERSION}/linux64/chrome-headless-shell-linux64.zip" \
 && unzip -q /tmp/chrome-headless-shell.zip -d /opt \
 && rm /tmp/chrome-headless-shell.zip \
 && apt-get purge -y unzip \
 && apt-get autoremove -y \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /app/src ./src
COPY --from=build /app/adapter-pipepipe ./adapter-pipepipe
COPY --from=build /app/run-adapter.sh ./run-adapter.sh
COPY --from=build /opt/PipePipeExtractor /opt/PipePipeExtractor
COPY --from=build /opt/pipepipe /opt/pipepipe
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:$PATH \
    CHROME_BIN=/opt/chrome-headless-shell-linux64/chrome-headless-shell \
    PIPEPIPE_PROVIDER_KT=/opt/pipepipe/LocalDomPoTokenProvider.kt \
    SABR_HOST=0.0.0.0 \
    SABR_PORT=18765 \
    SABR_DATA_DIR=/data \
    SABR_DOWNLOAD_DIR=/data/downloads
VOLUME ["/data"]
EXPOSE 18765
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s \
  CMD curl -sf http://127.0.0.1:18765/healthz || exit 1
ENTRYPOINT ["bash", "./run-adapter.sh"]

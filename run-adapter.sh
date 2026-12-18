#!/usr/bin/env bash
# Run the gateway with the PipePipe adapter wired (resident minter +
# extractor resolve). Build first with adapter-pipepipe/build-adapter.sh.
#
# Required env: JAVA_HOME (JDK 25), CHROME_BIN, and token keys
# (SABR_GOOGLE_API_KEY + SABR_REQUEST_KEY or PIPEPIPE_PROVIDER_KT).
# Gateway env: SABR_HOST/SABR_PORT/SABR_API_KEY/SABR_DATA_DIR/
# SABR_DOWNLOAD_DIR. SABR_DOWNLOADER=curl for sandboxes that block JVM TCP.
set -euo pipefail
cd "$(dirname "$0")"
JAVA="${JAVA_HOME:?set JAVA_HOME to JDK 25}/bin/java"
CP="adapter-pipepipe/build/classes:$(ls adapter-pipepipe/libs/*.jar | grep -v wire-compiler | tr '\n' ':')"
exec "$JAVA" -cp "$CP" com.qjt0409.sabrgateway.adapter.AdapterMain

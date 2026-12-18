#!/usr/bin/env bash
# Anonymous mweb resolve probe: build PipePipeExtractor from source,
# mint a PO token with headless Chromium, resolve one video.
#
# Required env:
#   PIPEPIPE_EXTRACTOR_DIR  PipePipeExtractor checkout (submodule of PipePipe)
#   JAVA_HOME               JDK 25 (extractor toolchain requirement)
#   CHROME_BIN              chrome-headless-shell / Chromium binary
#   SABR_GOOGLE_API_KEY + SABR_REQUEST_KEY, or PIPEPIPE_PROVIDER_KT
# Optional: VIDEO_ID (default dQw4w9WgXcQ), SABR_DOWNLOADER=curl
#   (sandbox egress proxies that block JVM TCP but allow curl)
set -euo pipefail
cd "$(dirname "$0")"
VIDEO_ID="${VIDEO_ID:-dQw4w9WgXcQ}"
EXT="${PIPEPIPE_EXTRACTOR_DIR:?set PIPEPIPE_EXTRACTOR_DIR}"
JAVA="${JAVA_HOME:?set JAVA_HOME to JDK 25}/bin/java"
JAVAC="${JAVA_HOME}/bin/javac"

mkdir -p libs build/gen build/classes
MC=https://repo1.maven.org/maven2
fetch() { # fetch <url> <file>
  [ -s "libs/$2" ] || curl -sfL -o "libs/$2" "$1"
}
fetch $MC/org/jsoup/jsoup/1.22.2/jsoup-1.22.2.jar jsoup.jar
fetch $MC/org/java-websocket/Java-WebSocket/1.6.0/Java-WebSocket-1.6.0.jar websocket.jar
fetch $MC/org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar slf4j.jar
fetch $MC/com/github/spotbugs/spotbugs-annotations/4.10.2/spotbugs-annotations-4.10.2.jar spotbugs.jar
fetch $MC/com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2.jar jsr305.jar
fetch $MC/org/nibor/autolink/autolink/0.12.0/autolink-0.12.0.jar autolink.jar
fetch $MC/com/google/protobuf/protobuf-java/4.35.1/protobuf-java-4.35.1.jar protobuf.jar
fetch $MC/com/squareup/okhttp3/okhttp-jvm/5.4.0/okhttp-jvm-5.4.0.jar okhttp.jar
fetch $MC/com/squareup/okio/okio-jvm/3.17.0/okio-jvm-3.17.0.jar okio.jar
fetch $MC/org/jetbrains/kotlin/kotlin-stdlib/2.2.21/kotlin-stdlib-2.2.21.jar kotlin.jar
fetch $MC/org/jetbrains/annotations/26.0.2-1/annotations-26.0.2-1.jar annotations.jar
fetch $MC/org/brotli/dec/0.1.2/dec-0.1.2.jar brotli.jar
fetch $MC/org/apache/commons/commons-lang3/3.20.0/commons-lang3-3.20.0.jar lang3.jar
fetch $MC/org/bouncycastle/bcprov-jdk18on/1.85/bcprov-jdk18on-1.85.jar bcprov.jar
fetch $MC/org/json/json/20260522/json-20260522.jar json.jar
fetch $MC/com/squareup/wire/wire-runtime-jvm/6.4.1/wire-runtime-jvm-6.4.1.jar wire-runtime.jar
fetch $MC/com/squareup/wire/wire-compiler/6.4.1/wire-compiler-6.4.1-jar-with-dependencies.jar wire-compiler.jar
fetch "https://jitpack.io/com/github/TeamNewPipe/nanojson/1d9e1aea9049fc9f85e68b43ba39fe7be1c1f751/nanojson-1d9e1aea9049fc9f85e68b43ba39fe7be1c1f751.jar" nanojson.jar

# Wire codegen for the two .proto files, then compile extractor +
# timeago-parser + this probe with plain javac (no Gradle needed).
"$JAVA" -jar libs/wire-compiler.jar \
  --proto_path="$EXT/extractor/src/main/proto" --java_out=build/gen \
  NicoNicoBulletComments.proto youtubeFilters.proto >/dev/null
CP="build/classes:$(ls libs/*.jar | grep -v wire-compiler | tr '\n' ':')"
find "$EXT/timeago-parser/src/main/java" "$EXT/extractor/src/main/java" \
  build/gen -name '*.java' > build/sources.txt
"$JAVAC" -encoding UTF-8 -cp "$CP" -d build/classes @build/sources.txt
"$JAVAC" -encoding UTF-8 -cp "$CP" -d build/classes ResolveProbe.java

TOKEN_JSON="$(mktemp /tmp/sabr-token-XXXXXX.json)"
trap 'rm -f "$TOKEN_JSON"' EXIT
node mint-token.mjs "$VIDEO_ID" "$TOKEN_JSON"
"$JAVA" -cp "$CP" ResolveProbe "$VIDEO_ID" "$TOKEN_JSON"

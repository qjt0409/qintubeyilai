package com.qjt0409.sabrgateway.adapter;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;
import com.qjt0409.sabrgateway.core.Core.Json;
import com.qjt0409.sabrgateway.spi.Spi.EngineException;
import com.qjt0409.sabrgateway.spi.Spi.JsDecoder;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.exceptions.AntiBotException;
import org.schabi.newpipe.extractor.exceptions.ParsingException;
import org.schabi.newpipe.extractor.services.youtube.YoutubeApiDecoder;
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptDecoder;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local sig/n decoder: server-side port of PipePipeClient's
 * WebViewJavaScriptDecoder. Player discovery (embed page, then iframe
 * API), 24h on-disk player cache and signatureTimestamp extraction are
 * the same; the EJS solver runs in a resident Node child process
 * (decoder/decoder.mjs) instead of a WebView. Wired into the extractor
 * via YoutubeApiDecoder.setLocalDecoder, so the api.pipepipe.dev remote
 * fallback is only reached if this decoder throws.
 *
 * Env: SABR_NODE_BIN (default "node"), SABR_DECODER_SCRIPT (default
 * adapter-pipepipe/decoder/decoder.mjs relative to the working dir).
 */
public final class LocalJsDecoder implements YoutubeJavaScriptDecoder, JsDecoder {
    private static final String PLAYER_URL =
            "https://www.youtube.com/s/player/%s/player_ias.vflset/en_US/base.js";
    private static final String IFRAME_URL = "https://www.youtube.com/iframe_api";
    private static final String[] EMBED_URL_FORMATS = {
            "https://www.youtube-nocookie.com/embed/%s?html5=1",
            "https://www.youtube.com/embed/%s?html5=1"
    };
    private static final long PLAYER_CACHE_TTL_MS = 24L * 60 * 60 * 1000;
    private static final Pattern EMBED_PLAYER_PATTERN =
            Pattern.compile("jsUrl.{0,64}?/s/player/([a-z0-9]{8})/");
    private static final Pattern PLAYER_PATTERN =
            Pattern.compile("player\\\\/([a-z0-9]{8})\\\\/");
    private static final Pattern SIGNATURE_TIMESTAMP_PATTERN =
            Pattern.compile("signatureTimestamp\\s*[:=]\\s*(\\d+)");

    private final Path dataDir;
    private final AtomicLong ids = new AtomicLong();
    private Process process;
    private BufferedWriter stdin;
    private BufferedReader stdout;
    private String loadedPlayerId;
    private String preparedPlayerId;
    private String preparedPlayerCode;

    public LocalJsDecoder(Path dataDir) {
        this.dataDir = dataDir;
    }

    @Override
    public boolean wired() {
        return true;
    }

    @Override
    public String decode(String playerJs, String input) throws EngineException {
        throw new EngineException("JS_DECODER_BATCH_ONLY",
                "use decodeBatch(playerId, signatures, throttlingParameters)");
    }

    // ---- player metadata (port of getPlayerData / refreshPlayerData) ----

    @Nonnull
    @Override
    public synchronized PlayerData getPlayerData(@Nonnull String videoId)
            throws IOException, AntiBotException, ParsingException {
        Path metaFile = dataDir.resolve("youtube-player-meta.json");
        String cachedId = null;
        int cachedTimestamp = 0;
        long expiresAt = 0;
        if (Files.isRegularFile(metaFile)) {
            try {
                JsonObject meta = JsonParser.object()
                        .from(Files.readString(metaFile));
                cachedId = meta.getString("playerId");
                cachedTimestamp = meta.getInt("signatureTimestamp", 0);
                expiresAt = meta.getLong("expiresAt", 0);
            } catch (Exception ignored) {
                cachedId = null;
            }
        }
        boolean playerOnDisk = cachedId != null && cachedTimestamp != 0
                && Files.isRegularFile(playerFile(cachedId));
        if (playerOnDisk && System.currentTimeMillis() < expiresAt) {
            prepareCachedPlayer(cachedId);
            return new PlayerData(cachedId, cachedTimestamp);
        }
        try {
            return refreshPlayerData(videoId, metaFile);
        } catch (IOException | AntiBotException | ParsingException
                 | RuntimeException e) {
            if (!playerOnDisk) {
                throw e;
            }
            // A stored player keeps producing valid signatures long after
            // its metadata expired; reuse it when YouTube is unreachable.
            System.err.println("local decoder: metadata refresh failed, reusing "
                    + cachedId + ": " + e.getMessage());
            prepareCachedPlayer(cachedId);
            return new PlayerData(cachedId, cachedTimestamp);
        }
    }

    private PlayerData refreshPlayerData(String videoId, Path metaFile)
            throws IOException, AntiBotException, ParsingException {
        String playerId = findPlayerId(videoId);
        Path file = playerFile(playerId);
        String playerCode = Files.isRegularFile(file)
                ? Files.readString(file) : fetchAndCachePlayer(playerId, file);
        Matcher m = SIGNATURE_TIMESTAMP_PATTERN.matcher(playerCode);
        if (!m.find()) {
            throw new ParsingException("Could not find signature timestamp");
        }
        int timestamp = Integer.parseInt(m.group(1));
        preparedPlayerId = playerId;
        preparedPlayerCode = playerCode;
        Files.createDirectories(dataDir);
        Files.writeString(metaFile, "{\"playerId\":" + Json.esc(playerId)
                + ",\"signatureTimestamp\":" + timestamp
                + ",\"expiresAt\":"
                + (System.currentTimeMillis() + PLAYER_CACHE_TTL_MS) + "}");
        System.out.println("local decoder: player " + playerId
                + " signatureTimestamp " + timestamp
                + " chars " + playerCode.length());
        return new PlayerData(playerId, timestamp);
    }

    private String findPlayerId(String videoId)
            throws IOException, AntiBotException, ParsingException {
        List<String> urls = new ArrayList<>();
        for (String format : EMBED_URL_FORMATS) {
            urls.add(String.format(format, videoId));
        }
        urls.add(IFRAME_URL);
        Exception failure = null;
        for (String url : urls) {
            try {
                String body = NewPipe.getDownloader().get(url).responseBody();
                Matcher matcher = (IFRAME_URL.equals(url)
                        ? PLAYER_PATTERN : EMBED_PLAYER_PATTERN).matcher(body);
                if (matcher.find()) {
                    return matcher.group(1);
                }
                throw new ParsingException("Could not find YouTube player ID in " + url);
            } catch (IOException | AntiBotException | ParsingException
                     | RuntimeException e) {
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
            }
        }
        if (failure instanceof IOException io) throw io;
        if (failure instanceof AntiBotException ab) throw ab;
        if (failure instanceof RuntimeException re) throw re;
        throw (ParsingException) failure;
    }

    private Path playerFile(String playerId) {
        return dataDir.resolve("youtube-player-" + playerId + ".js");
    }

    private void prepareCachedPlayer(String playerId) throws IOException {
        preparedPlayerCode = Files.readString(playerFile(playerId));
        preparedPlayerId = playerId;
    }

    private String fetchAndCachePlayer(String playerId, Path file)
            throws IOException, AntiBotException {
        String code = NewPipe.getDownloader()
                .get(String.format(PLAYER_URL, playerId)).responseBody();
        Files.createDirectories(dataDir);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, code);
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (var stream = Files.list(dataDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith("youtube-player-") && name.endsWith(".js")
                        && !p.equals(file)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        return code;
    }

    // ---- decode batch via resident Node solver ----

    @Nonnull
    @Override
    public synchronized YoutubeApiDecoder.BatchDecodeResult decodeBatch(
            @Nonnull String playerId,
            @Nullable List<String> signatures,
            @Nullable List<String> throttlingParameters)
            throws IOException, AntiBotException, ParsingException {
        boolean hasN = throttlingParameters != null && !throttlingParameters.isEmpty();
        boolean hasSig = signatures != null && !signatures.isEmpty();
        StringBuilder req = new StringBuilder("{\"id\":")
                .append(ids.incrementAndGet())
                .append(",\"playerId\":").append(Json.esc(playerId));
        if (!playerId.equals(loadedPlayerId)) {
            String playerCode = playerId.equals(preparedPlayerId)
                    && preparedPlayerCode != null
                    ? preparedPlayerCode : fetchPlayerCode(playerId);
            req.append(",\"player\":").append(Json.esc(playerCode));
        }
        if (playerId.equals(preparedPlayerId)) {
            preparedPlayerId = null;
            preparedPlayerCode = null;
        }
        req.append(",\"requests\":[");
        boolean first = true;
        if (hasN) {
            req.append(requestJson("n", throttlingParameters));
            first = false;
        }
        if (hasSig) {
            if (!first) req.append(',');
            req.append(requestJson("sig", signatures));
        }
        req.append("]}");
        String line = sendToDecoder(req.toString());
        loadedPlayerId = playerId;
        return parseResult(line, hasN, hasSig);
    }

    private String fetchPlayerCode(String playerId)
            throws IOException, AntiBotException {
        Path file = playerFile(playerId);
        if (Files.isRegularFile(file)) {
            return Files.readString(file);
        }
        return fetchAndCachePlayer(playerId, file);
    }

    private static String requestJson(String type, List<String> values) {
        StringBuilder sb = new StringBuilder("{\"type\":").append(Json.esc(type))
                .append(",\"challenges\":[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.esc(values.get(i)));
        }
        return sb.append("]}").toString();
    }

    private synchronized String sendToDecoder(String request) throws IOException {
        ensureProcess();
        try {
            stdin.write(request);
            stdin.newLine();
            stdin.flush();
            String line = stdout.readLine();
            if (line == null) {
                process = null;
                loadedPlayerId = null;
                throw new IOException("decoder process exited unexpectedly");
            }
            if (!line.contains("\"ok\":true")) {
                String error = Json.str(line, "error");
                loadedPlayerId = null;
                throw new IOException("local decoder failed: " + error);
            }
            return line;
        } catch (IOException e) {
            process = null;
            loadedPlayerId = null;
            throw e;
        }
    }

    private void ensureProcess() throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        loadedPlayerId = null;
        String node = env("SABR_NODE_BIN", "node");
        String script = env("SABR_DECODER_SCRIPT",
                Path.of("adapter-pipepipe", "decoder", "decoder.mjs").toString());
        ProcessBuilder pb = new ProcessBuilder(node, script);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        process = pb.start();
        stdin = new BufferedWriter(new OutputStreamWriter(
                process.getOutputStream(), StandardCharsets.UTF_8));
        stdout = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8));
        System.out.println("decoder child process started: " + script);
    }

    private static YoutubeApiDecoder.BatchDecodeResult parseResult(
            String line, boolean hasN, boolean hasSig) throws ParsingException {
        try {
            JsonObject root = JsonParser.object().from(line);
            JsonArray responses = root.getArray("responses");
            Map<String, String> sigs = new HashMap<>();
            Map<String, String> ns = new HashMap<>();
            for (int i = 0; i < responses.size(); i++) {
                JsonObject response = responses.getObject(i);
                if (!"result".equals(response.getString("type"))) {
                    throw new ParsingException(
                            "Decoder response returned " + response);
                }
                Map<String, String> destination =
                        hasN && (i == 0 || !hasSig) ? ns : sigs;
                JsonObject data = response.getObject("data");
                for (String key : data.keySet()) {
                    destination.put(key, data.getString(key));
                }
            }
            return new YoutubeApiDecoder.BatchDecodeResult(sigs, ns);
        } catch (ParsingException e) {
            throw e;
        } catch (Exception e) {
            throw new ParsingException("Could not parse decoder result", e);
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}

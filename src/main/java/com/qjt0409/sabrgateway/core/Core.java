package com.qjt0409.sabrgateway.core;

import com.qjt0409.sabrgateway.model.Models.*;
import com.qjt0409.sabrgateway.spi.Spi.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Core {
    private Core() {}

    public record Config(String host, int port, String apiKey, Path dataDir, Path downloadDir) {
        public static Config fromEnv() {
            Path data = Path.of(env("SABR_DATA_DIR", "data"));
            return new Config(
                    env("SABR_HOST", "127.0.0.1"),
                    Integer.parseInt(env("SABR_PORT", "18765")),
                    System.getenv("SABR_API_KEY"),
                    data,
                    Path.of(env("SABR_DOWNLOAD_DIR", data.resolve("downloads").toString())));
        }
        private static String env(String k, String d) {
            String v = System.getenv(k);
            return v == null || v.isBlank() ? d : v;
        }
    }

    /** Minimal JSON writer + flat-object field extraction. Enough for this API's
     *  request bodies; responses are built with the writer only. */
    public static final class Json {
        private Json() {}
        public static String esc(String s) {
            if (s == null) return "null";
            StringBuilder b = new StringBuilder("\"");
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    case '\n' -> b.append("\\n");
                    case '\r' -> b.append("\\r");
                    case '\t' -> b.append("\\t");
                    default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
                }
            }
            return b.append('"').toString();
        }
        public static String str(String body, String field) {
            if (body == null) return null;
            Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                    .matcher(body);
            if (!m.find()) return null;
            return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\")
                    .replace("\\n", "\n").replace("\\/", "/");
        }
        public static Integer integer(String body, String field) {
            if (body == null) return null;
            Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?\\d+)").matcher(body);
            return m.find() ? Integer.valueOf(m.group(1)) : null;
        }
        public static String error(String code, String message) {
            return "{\"error\":{\"code\":" + esc(code) + ",\"message\":" + esc(message) + "}}";
        }
    }

    /** Cookie header persisted to dataDir/session.cookies with 0600 perms.
     *  Status never echoes cookie values. */
    public static final class FileLoginSession implements LoginSessionProvider {
        private final Path file;
        private volatile String cookies;
        private volatile Instant updatedAt;

        public FileLoginSession(Path dataDir) {
            this.file = dataDir.resolve("session.cookies");
            try {
                if (Files.exists(file)) {
                    cookies = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (cookies.isEmpty()) cookies = null;
                    updatedAt = Files.getLastModifiedTime(file).toInstant();
                }
            } catch (IOException ignored) { cookies = null; }
        }

        static Map<String, String> parse(String header) {
            Map<String, String> out = new HashMap<>();
            if (header == null) return out;
            for (String pair : header.split(";")) {
                int i = pair.indexOf('=');
                if (i > 0) out.put(pair.substring(0, i).trim(), pair.substring(i + 1).trim());
            }
            return out;
        }

        @Override public SessionStatus status() {
            Map<String, String> c = parse(cookies);
            boolean loginInfo = c.containsKey("LOGIN_INFO");
            boolean sapisid = List.of("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID")
                    .stream().anyMatch(k -> c.getOrDefault(k, "").length() > 0);
            return new SessionStatus(cookies != null, loginInfo && sapisid, loginInfo, sapisid, updatedAt);
        }

        @Override public synchronized void setCookies(String cookieHeader) throws EngineException {
            if (cookieHeader == null || cookieHeader.isBlank())
                throw new EngineException("INVALID_COOKIES", "cookieHeader is empty");
            cookies = cookieHeader.trim();
            updatedAt = Instant.now();
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, cookies, StandardCharsets.UTF_8);
                try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); }
                catch (UnsupportedOperationException ignored) {}
            } catch (IOException e) {
                throw new EngineException("SESSION_STORE_FAILED", "could not persist session", e);
            }
        }

        @Override public synchronized void clear() {
            cookies = null; updatedAt = Instant.now();
            try { Files.deleteIfExists(file); } catch (IOException ignored) {}
        }

        @Override public String cookieHeader() { return cookies; }
    }

    public static final class InMemoryJobStore implements DownloadJobStore {
        private final Map<String, DownloadJob> jobs = new ConcurrentHashMap<>();
        @Override public DownloadJob create(DownloadRequest r) {
            Instant now = Instant.now();
            DownloadJob j = new DownloadJob(UUID.randomUUID().toString(), JobState.QUEUED, r,
                    null, 0, null, null, null, null, null, now, now);
            jobs.put(j.id(), j);
            return j;
        }
        @Override public DownloadJob get(String id) { return jobs.get(id); }
        @Override public List<DownloadJob> list() {
            List<DownloadJob> l = new ArrayList<>(jobs.values());
            l.sort(Comparator.comparing(DownloadJob::createdAt).reversed());
            return l;
        }
        @Override public void update(DownloadJob j) { jobs.put(j.id(), j); }
        @Override public boolean delete(String id) { return jobs.remove(id) != null; }
    }

    /** Placeholder engine until the PipePipe adapter is wired. The API surface
     *  is complete; resolve/download fail with a stable machine-readable code. */
    public static final class NotWiredEngine implements ExtractorEngine, SabrDownloadDriver,
            PoTokenProvider, JsDecoder {
        @Override public boolean wired() { return false; }
        @Override public ResolveResult resolve(VideoRef ref, String client) throws EngineException {
            throw new EngineException("ENGINE_NOT_WIRED",
                    "PipePipe extractor adapter is not wired yet; see docs/PIPEPIPE-INTEGRATION.md");
        }
        @Override public java.nio.file.Path download(DownloadJob job, Path out,
                AtomicBoolean cancelled, java.util.function.Consumer<DownloadJob> progress)
                throws EngineException {
            throw new EngineException("ENGINE_NOT_WIRED",
                    "SABR download driver is not wired yet; see docs/PIPEPIPE-INTEGRATION.md");
        }
        @Override public PoTokenResult playerPoToken(String videoId) throws EngineException {
            throw new EngineException("TOKEN_PROVIDER_NOT_WIRED",
                    "PO token provider (headless Chromium BotGuard) is not wired yet");
        }
        @Override public void invalidate() {}
        @Override public String decode(String playerJs, String input) throws EngineException {
            throw new EngineException("JS_DECODER_NOT_WIRED", "JS decoder is not wired yet");
        }
    }

    /** Orchestrates resolve + async download jobs on top of the SPI. */
    public static final class GatewayService {
        public final Config config;
        public final ExtractorEngine engine;
        public final SabrDownloadDriver driver;
        public final LoginSessionProvider session;
        public final PoTokenProvider tokenProvider;
        public final JsDecoder jsDecoder;
        public final DownloadJobStore store = new InMemoryJobStore();
        private final ExecutorService executor = Executors.newFixedThreadPool(2);
        private final Map<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

        public GatewayService(Config config, ExtractorEngine engine, SabrDownloadDriver driver,
                              LoginSessionProvider session, PoTokenProvider tokenProvider,
                              JsDecoder jsDecoder) {
            this.config = config; this.engine = engine; this.driver = driver;
            this.session = session; this.tokenProvider = tokenProvider; this.jsDecoder = jsDecoder;
        }

        public static String extractVideoId(String videoId, String url) {
            if (videoId != null && videoId.matches("[A-Za-z0-9_-]{6,20}")) return videoId;
            if (url == null) return null;
            Matcher m = Pattern.compile("(?:v=|youtu\\.be/|/shorts/|/live/|/embed/)([A-Za-z0-9_-]{6,20})")
                    .matcher(url);
            return m.find() ? m.group(1) : null;
        }

        /** Logged-in requests are forced to mweb, exactly like PipePipe. */
        public String effectiveClient(String requested) {
            if (session.status().loggedIn()) return "mweb";
            return switch (requested == null ? "" : requested) {
                case "mweb", "tv_samsung" -> requested;
                default -> "visionos";
            };
        }

        public ResolveResult resolve(String videoId, String url, String client) throws EngineException {
            String id = extractVideoId(videoId, url);
            if (id == null) throw new EngineException("INVALID_VIDEO", "videoId or a YouTube url is required");
            return engine.resolve(new VideoRef(id, url), effectiveClient(client));
        }

        public DownloadJob submitDownload(DownloadRequest req) throws EngineException {
            String id = extractVideoId(req.videoId(), req.url());
            if (id == null) throw new EngineException("INVALID_VIDEO", "videoId or a YouTube url is required");
            DownloadRequest normalized = new DownloadRequest(id, req.url(), req.videoItag(),
                    req.audioItag(), req.quality() == null ? "best" : req.quality(),
                    req.container() == null ? "mkv" : req.container(), req.outputName(),
                    effectiveClient(req.client()));
            DownloadJob job = store.create(normalized);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            cancelFlags.put(job.id(), cancelled);
            executor.submit(() -> runJob(job, cancelled));
            return job;
        }

        private void runJob(DownloadJob job, AtomicBoolean cancelled) {
            try {
                store.update(job.withState(JobState.DOWNLOADING, null, null));
                Files.createDirectories(config.downloadDir());
                Path out = driver.download(job, config.downloadDir(), cancelled, store::update);
                DownloadJob cur = store.get(job.id());
                store.update(new DownloadJob(job.id(),
                        cancelled.get() ? JobState.CANCELLED : JobState.COMPLETED,
                        job.request(), cur == null ? null : cur.title(),
                        cur == null ? 0 : cur.bytesDownloaded(), cur == null ? null : cur.bytesTotal(),
                        1.0, out == null ? null : out.getFileName().toString(),
                        null, null, job.createdAt(), Instant.now()));
            } catch (EngineException e) {
                store.update(job.withState(
                        cancelled.get() ? JobState.CANCELLED : JobState.FAILED, e.code, e.getMessage()));
            } catch (Exception e) {
                store.update(job.withState(JobState.FAILED, "INTERNAL", String.valueOf(e.getMessage())));
            } finally {
                cancelFlags.remove(job.id());
            }
        }

        public boolean cancel(String id) {
            AtomicBoolean f = cancelFlags.get(id);
            DownloadJob j = store.get(id);
            if (j == null) return false;
            if (f != null) f.set(true);
            if (j.state() == JobState.QUEUED)
                store.update(j.withState(JobState.CANCELLED, null, null));
            return true;
        }
    }
}

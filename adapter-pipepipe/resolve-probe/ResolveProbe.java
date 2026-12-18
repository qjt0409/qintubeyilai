import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.downloader.CancellableCall;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.AntiBotException;
import org.schabi.newpipe.extractor.services.youtube.YoutubePoTokenResult;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anonymous mweb resolve probe: PipePipeExtractor + PO token minted by
 * mint-token.mjs (headless Chromium). Usage:
 *   java ResolveProbe <videoId> <tokenJsonFile>
 * Prints metadata and format list; never prints the token.
 */
public final class ResolveProbe {

    static final class OkDownloader extends Downloader {
        private final OkHttpClient client;

        OkDownloader() {
            OkHttpClient.Builder b = new OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS);
            String proxyUrl = System.getenv("https_proxy");
            if (proxyUrl == null || proxyUrl.isEmpty()) {
                proxyUrl = System.getenv("HTTPS_PROXY");
            }
            if (proxyUrl != null && !proxyUrl.isEmpty()) {
                URI u = URI.create(proxyUrl);
                b.proxy(new Proxy(Proxy.Type.HTTP,
                        new InetSocketAddress(u.getHost(), u.getPort())));
                if (u.getUserInfo() != null) {
                    String[] parts = u.getUserInfo().split(":", 2);
                    String user = java.net.URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                    String pass = parts.length > 1
                            ? java.net.URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                    Authenticator auth = (route, response) -> response.request().newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(user, pass))
                            .build();
                    b.proxyAuthenticator(auth);
                }
            }
            client = b.build();
        }

        @Override
        public Response execute(@Nonnull Request request) throws IOException, AntiBotException {
            okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(request.url());
            if (request.headers() != null) {
                request.headers().forEach((name, values) -> {
                    if (values != null) {
                        values.forEach(v -> rb.addHeader(name, v));
                    }
                });
            }
            String method = request.httpMethod();
            byte[] data = request.dataToSend();
            if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                rb.method(method, RequestBody.create(
                        data == null ? new byte[0] : data,
                        MediaType.parse("application/octet-stream")));
            } else {
                rb.method(method, null);
            }
            OkHttpClient c = request.followRedirects()
                    ? client
                    : client.newBuilder().followRedirects(false)
                            .followSslRedirects(false).build();
            try (okhttp3.Response resp = c.newCall(rb.build()).execute()) {
                byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
                Map<String, List<String>> headers = new HashMap<>();
                resp.headers().forEach(p -> headers
                        .computeIfAbsent(p.getFirst(), k -> new ArrayList<>())
                        .add(p.getSecond()));
                String body = new String(raw, StandardCharsets.UTF_8);
                if (resp.code() == 429) {
                    throw new AntiBotException("HTTP 429 for " + request.url());
                }
                return new Response(resp.code(), resp.message(), headers, body, raw,
                        resp.request().url().toString());
            }
        }

        @Override
        public CancellableCall executeAsync(@Nonnull Request request,
                                            AsyncCallback callback)
                throws IOException, AntiBotException {
            // Probe only needs sync; run inline and report through callback.
            okhttp3.Call dummy = client.newCall(
                    new okhttp3.Request.Builder().url(request.url()).build());
            CancellableCall call = new CancellableCall(dummy);
            try {
                callback.onSuccess(execute(request));
            } catch (Exception e) {
                callback.onError(e);
            } finally {
                call.setFinished();
            }
            return call;
        }
    }


    /**
     * Probe-only downloader shelling out to curl. Needed where the sandbox
     * egress proxy blocks raw TCP from the JVM but allows curl; production
     * uses OkDownloader with direct egress.
     */
    static final class CurlDownloader extends Downloader {
        @Override
        public Response execute(@Nonnull Request request) throws IOException {
            Path dir = Files.createTempDirectory("sabr-curl-");
            try {
                Path headerFile = dir.resolve("headers.txt");
                Path bodyFile = dir.resolve("body.bin");
                List<String> cmd = new ArrayList<>(List.of(
                        "curl", "-sS", "--max-time", "90",
                        "-X", request.httpMethod(),
                        "-D", headerFile.toString(),
                        "-o", bodyFile.toString(),
                        "-w", "%{http_code} %{url_effective}"));
                if (request.followRedirects()) {
                    cmd.add("-L");
                }
                if (request.headers() != null) {
                    request.headers().forEach((name, values) -> {
                        if (values != null) {
                            values.forEach(v -> {
                                cmd.add("-H");
                                cmd.add(name + ": " + v);
                            });
                        }
                    });
                }
                if (request.dataToSend() != null) {
                    Path dataFile = dir.resolve("data.bin");
                    Files.write(dataFile, request.dataToSend());
                    cmd.add("--data-binary");
                    cmd.add("@" + dataFile);
                }
                cmd.add(request.url());
                Process proc = new ProcessBuilder(cmd)
                        .redirectErrorStream(true).start();
                String out = new String(proc.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8).trim();
                int exit;
                try {
                    exit = proc.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                if (exit != 0) {
                    throw new IOException("curl exit " + exit + ": " + out);
                }
                int code = Integer.parseInt(out.substring(0, 3));
                String latestUrl = out.length() > 4 ? out.substring(4) : request.url();
                byte[] raw = Files.exists(bodyFile)
                        ? Files.readAllBytes(bodyFile) : new byte[0];
                Map<String, List<String>> headers = new HashMap<>();
                if (Files.exists(headerFile)) {
                    for (String line : Files.readAllLines(headerFile)) {
                        int idx = line.indexOf(':');
                        if (idx > 0) {
                            headers.computeIfAbsent(line.substring(0, idx).trim(),
                                            k -> new ArrayList<>())
                                    .add(line.substring(idx + 1).trim());
                        }
                    }
                }
                return new Response(code, "", headers,
                        new String(raw, StandardCharsets.UTF_8), raw, latestUrl);
            } finally {
                try (var stream = Files.walk(dir)) {
                    stream.sorted(java.util.Comparator.reverseOrder())
                            .forEach(f -> {
                                try { Files.deleteIfExists(f); } catch (IOException ignored) {}
                            });
                }
            }
        }

        @Override
        public CancellableCall executeAsync(@Nonnull Request request,
                                            AsyncCallback callback) {
            okhttp3.Call dummy = new OkHttpClient().newCall(
                    new okhttp3.Request.Builder().url(request.url()).build());
            CancellableCall call = new CancellableCall(dummy);
            Thread t = new Thread(() -> {
                try {
                    callback.onSuccess(execute(request));
                } catch (Exception e) {
                    callback.onError(e);
                } finally {
                    call.setFinished();
                }
            });
            t.setDaemon(true);
            t.start();
            return call;
        }
    }

    private static String jsonField(String json, String field) {
        Matcher m = Pattern.compile(
                "\"" + field + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        if (!m.find()) {
            return null;
        }
        return m.group(1).replace("\\/", "/").replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }

    public static void main(String[] args) throws Exception {
        String videoId = args.length > 0 ? args[0] : "dQw4w9WgXcQ";
        Path tokenFile = Path.of(args.length > 1 ? args[1] : "/tmp/sabr-token.json");
        String json = Files.readString(tokenFile);
        String visitorData = jsonField(json, "visitorData");
        String clientVersion = jsonField(json, "clientVersion");
        String playerPoToken = jsonField(json, "playerPoToken");
        String userSessionId = jsonField(json, "userSessionId");
        if (visitorData == null || clientVersion == null || playerPoToken == null) {
            throw new IllegalStateException("token json missing fields");
        }
        System.out.println("token loaded: clientVersion=" + clientVersion
                + " tokenLen=" + playerPoToken.length()
                + " binding=" + jsonField(json, "binding"));

        Downloader downloader = "curl".equals(System.getenv("SABR_DOWNLOADER"))
                ? new CurlDownloader() : new OkDownloader();
        System.out.println("downloader: " + downloader.getClass().getSimpleName());
        NewPipe.init(downloader);
        NewPipe.setYoutubePlayerClient("mweb");
        NewPipe.setYoutubePoTokenResolver(id -> {
            System.out.println("po token resolver called for " + id);
            return new YoutubePoTokenResult(
                    visitorData, clientVersion, playerPoToken, userSessionId);
        });

        String url = "https://www.youtube.com/watch?v=" + videoId;
        StreamInfo info = StreamInfo.getInfo(url);
        System.out.println("RESOLVE_OK");
        System.out.println("name: " + info.getName());
        System.out.println("uploader: " + info.getUploaderName());
        System.out.println("durationSeconds: " + info.getDuration());
        System.out.println("viewCount: " + info.getViewCount());
        System.out.println("streamType: " + info.getStreamType());
        System.out.println("videoOnlyStreams: " + info.getVideoOnlyStreams().size());
        for (VideoStream v : info.getVideoOnlyStreams()) {
            System.out.printf("  V itag=%d %s %s bitrate=%d delivery=%s urlLen=%d%n",
                    v.getItag(), v.getResolution(),
                    v.getFormat() == null ? "?" : v.getFormat().getName(),
                    v.getBitrate(), v.getDeliveryMethod(),
                    v.getUrl() == null ? 0 : v.getUrl().length());
        }
        System.out.println("videoStreams(muxed): " + info.getVideoStreams().size());
        for (VideoStream v : info.getVideoStreams()) {
            System.out.printf("  M itag=%d %s bitrate=%d delivery=%s%n",
                    v.getItag(), v.getResolution(), v.getBitrate(),
                    v.getDeliveryMethod());
        }
        System.out.println("audioStreams: " + info.getAudioStreams().size());
        for (AudioStream a : info.getAudioStreams()) {
            System.out.printf("  A itag=%d %s %s bitrate=%d delivery=%s urlLen=%d%n",
                    a.getItag(), a.getQuality(),
                    a.getFormat() == null ? "?" : a.getFormat().getName(),
                    a.getBitrate(), a.getDeliveryMethod(),
                    a.getUrl() == null ? 0 : a.getUrl().length());
        }
    }
}

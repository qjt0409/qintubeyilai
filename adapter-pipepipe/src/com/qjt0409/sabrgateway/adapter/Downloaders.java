package com.qjt0409.sabrgateway.adapter;

import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import org.schabi.newpipe.extractor.downloader.CancellableCall;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.AntiBotException;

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

/** Downloader implementations for PipePipeExtractor. OkDownloader is the
 *  production path (direct egress, optional https_proxy). CurlDownloader
 *  exists for sandboxes whose egress proxy blocks JVM TCP but allows curl;
 *  select with SABR_DOWNLOADER=curl. */
public final class Downloaders {
    private Downloaders() {}

    public static Downloader fromEnv() {
        return "curl".equals(System.getenv("SABR_DOWNLOADER"))
                ? new CurlDownloader() : new OkDownloader();
    }

public static final class OkDownloader extends Downloader {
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
public static final class CurlDownloader extends Downloader {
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

}

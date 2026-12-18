package com.qjt0409.sabrgateway.api;

import com.qjt0409.sabrgateway.core.Core.*;
import com.qjt0409.sabrgateway.model.Models.*;
import com.qjt0409.sabrgateway.spi.Spi.EngineException;
import com.sun.net.httpserver.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Public HTTP API, versioned under /api/v1. Other applications should code
 * against openapi.yaml, not against these classes.
 *
 *   GET    /healthz                          (no auth)
 *   GET    /api/v1/capabilities
 *   GET    /api/v1/session
 *   PUT    /api/v1/session/cookies           {cookieHeader}
 *   DELETE /api/v1/session
 *   POST   /api/v1/session/refresh
 *   POST   /api/v1/resolve                   {videoId|url, client?}
 *   POST   /api/v1/downloads                 {videoId|url, videoItag?, audioItag?,
 *                                             quality?, container?, outputName?, client?}
 *   GET    /api/v1/downloads
 *   GET    /api/v1/downloads/{id}
 *   POST   /api/v1/downloads/{id}/cancel
 *   DELETE /api/v1/downloads/{id}
 *   GET    /api/v1/downloads/{id}/file
 *   GET    /api/v1/stream/{videoId}          (reserved, not implemented yet)
 *
 * Auth: when SABR_API_KEY is set, every /api/v1 call needs
 * "Authorization: Bearer <key>" or "X-Api-Key: <key>".
 */
public final class HttpApiServer {
    private final GatewayService svc;
    private HttpServer server;

    public HttpApiServer(GatewayService svc) { this.svc = svc; }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(svc.config.host(), svc.config.port()), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
        System.out.println("sabr-gateway listening on http://" + svc.config.host() + ":" + svc.config.port()
                + "  engineWired=" + svc.engine.wired()
                + "  auth=" + (svc.config.apiKey() != null));
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            if (path.equals("/healthz")) { send(ex, 200, "{\"status\":\"ok\"}"); return; }
            if (!path.startsWith("/api/v1/")) { send(ex, 404, Json.error("NOT_FOUND", path)); return; }
            if (!authorized(ex)) { send(ex, 401, Json.error("UNAUTHORIZED", "missing or wrong API key")); return; }

            byte[] raw = ex.getRequestBody().readNBytes(1_000_001);
            if (raw.length > 1_000_000) {
                send(ex, 413, Json.error("BODY_TOO_LARGE", "request body over 1MB"));
                return;
            }
            String body = new String(raw, StandardCharsets.UTF_8);
            String[] seg = path.split("/"); // ["", "api", "v1", ...]

            if (seg.length == 4 && seg[3].equals("capabilities") && method.equals("GET")) {
                send(ex, 200, capabilitiesJson());
            } else if (seg.length >= 4 && seg[3].equals("session")) {
                session(ex, method, seg, body);
            } else if (seg.length == 4 && seg[3].equals("resolve") && method.equals("POST")) {
                ResolveResult r = svc.resolve(Json.str(body, "videoId"), Json.str(body, "url"),
                        Json.str(body, "client"));
                send(ex, 200, resolveJson(r));
            } else if (seg.length >= 4 && seg[3].equals("downloads")) {
                downloads(ex, method, seg, body);
            } else if (seg.length == 5 && seg[3].equals("stream") && method.equals("GET")) {
                // Reserved for later: proxied SABR playback stream for other apps.
                send(ex, 501, Json.error("STREAM_NOT_IMPLEMENTED",
                        "stream endpoint is reserved; use resolve + downloads for now"));
            } else {
                send(ex, 404, Json.error("NOT_FOUND", method + " " + path));
            }
        } catch (EngineException e) {
            send(ex, statusFor(e.code), Json.error(e.code, e.getMessage()));
        } catch (Exception e) {
            send(ex, 500, Json.error("INTERNAL", String.valueOf(e.getMessage())));
        }
    }

    private int statusFor(String code) {
        return switch (code) {
            case "INVALID_VIDEO", "INVALID_COOKIES" -> 400;
            case "ENGINE_NOT_WIRED", "TOKEN_PROVIDER_NOT_WIRED", "JS_DECODER_NOT_WIRED",
                 "SESSION_REFRESH_NOT_WIRED" -> 501;
            default -> 502;
        };
    }

    private boolean authorized(HttpExchange ex) {
        String key = svc.config.apiKey();
        if (key == null || key.isBlank()) return true;
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        String xkey = ex.getRequestHeaders().getFirst("X-Api-Key");
        return key.equals(xkey) || ("Bearer " + key).equals(auth);
    }

    private void session(HttpExchange ex, String method, String[] seg, String body) throws Exception {
        if (seg.length == 4 && method.equals("GET")) {
            send(ex, 200, sessionJson(svc.session.status()));
        } else if (seg.length == 5 && seg[4].equals("cookies") && method.equals("PUT")) {
            svc.session.setCookies(Json.str(body, "cookieHeader"));
            svc.tokenProvider.invalidate(); // login change invalidates the PO token minter
            send(ex, 200, sessionJson(svc.session.status()));
        } else if (seg.length == 4 && method.equals("DELETE")) {
            svc.session.clear();
            svc.tokenProvider.invalidate();
            send(ex, 200, sessionJson(svc.session.status()));
        } else if (seg.length == 5 && seg[4].equals("refresh") && method.equals("POST")) {
            svc.session.refresh();
            send(ex, 200, sessionJson(svc.session.status()));
        } else {
            send(ex, 404, Json.error("NOT_FOUND", method + " session"));
        }
    }

    private void downloads(HttpExchange ex, String method, String[] seg, String body) throws Exception {
        if (seg.length == 4 && method.equals("POST")) {
            DownloadRequest req = new DownloadRequest(
                    Json.str(body, "videoId"), Json.str(body, "url"),
                    Json.integer(body, "videoItag"), Json.integer(body, "audioItag"),
                    Json.str(body, "quality"), Json.str(body, "container"),
                    Json.str(body, "outputName"), Json.str(body, "client"));
            DownloadJob job = svc.submitDownload(req);
            send(ex, 202, jobJson(job));
        } else if (seg.length == 4 && method.equals("GET")) {
            StringBuilder b = new StringBuilder("{\"jobs\":[");
            List<DownloadJob> jobs = svc.store.list();
            for (int i = 0; i < jobs.size(); i++) {
                if (i > 0) b.append(',');
                b.append(jobJson(jobs.get(i)));
            }
            send(ex, 200, b.append("]}").toString());
        } else if (seg.length >= 5) {
            String id = seg[4];
            DownloadJob job = svc.store.get(id);
            if (job == null) { send(ex, 404, Json.error("JOB_NOT_FOUND", id)); return; }
            if (seg.length == 5 && method.equals("GET")) {
                send(ex, 200, jobJson(job));
            } else if (seg.length == 6 && seg[5].equals("cancel") && method.equals("POST")) {
                svc.cancel(id);
                send(ex, 200, jobJson(svc.store.get(id)));
            } else if (seg.length == 5 && method.equals("DELETE")) {
                svc.cancel(id);
                svc.store.delete(id);
                send(ex, 200, "{\"deleted\":true}");
            } else if (seg.length == 6 && seg[5].equals("file") && method.equals("GET")) {
                if (job.state() != JobState.COMPLETED || job.outputFile() == null) {
                    send(ex, 409, Json.error("FILE_NOT_READY", "job state is " + job.state()));
                    return;
                }
                Path file = svc.config.downloadDir().resolve(job.outputFile()).normalize();
                if (!file.startsWith(svc.config.downloadDir().normalize()) || !Files.exists(file)) {
                    send(ex, 404, Json.error("FILE_NOT_FOUND", job.outputFile()));
                    return;
                }
                ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                String fn = file.getFileName().toString();
                String encoded = java.net.URLEncoder.encode(fn, StandardCharsets.UTF_8)
                        .replace("+", "%20");
                ex.getResponseHeaders().set("Content-Disposition",
                        "attachment; filename*=UTF-8''" + encoded);
                ex.sendResponseHeaders(200, Files.size(file));
                try (OutputStream os = ex.getResponseBody()) { Files.copy(file, os); }
            } else {
                send(ex, 404, Json.error("NOT_FOUND", method + " downloads"));
            }
        } else {
            send(ex, 404, Json.error("NOT_FOUND", method + " downloads"));
        }
    }

    private String capabilitiesJson() {
        SessionStatus s = svc.session.status();
        return "{\"apiVersion\":\"v1\""
                + ",\"engineWired\":" + svc.engine.wired()
                + ",\"sabrDownloadWired\":" + svc.driver.wired()
                + ",\"poTokenProviderWired\":" + svc.tokenProvider.wired()
                + ",\"jsDecoderWired\":" + svc.jsDecoder.wired()
                + ",\"loggedIn\":" + s.loggedIn()
                + ",\"clients\":" + (s.loggedIn() ? "[\"mweb\"]" : "[\"visionos\",\"tv_samsung\",\"mweb\"]")
                + ",\"features\":{\"resolve\":true,\"downloads\":true,\"session\":true,\"stream\":false}"
                + "}";
    }

    private String sessionJson(SessionStatus s) {
        return "{\"configured\":" + s.configured()
                + ",\"loggedIn\":" + s.loggedIn()
                + ",\"hasLoginInfo\":" + s.hasLoginInfo()
                + ",\"hasSapisid\":" + s.hasSapisid()
                + ",\"updatedAt\":" + (s.updatedAt() == null ? "null" : Json.esc(s.updatedAt().toString()))
                + "}";
    }

    private String resolveJson(ResolveResult r) {
        StringBuilder b = new StringBuilder();
        b.append("{\"videoId\":").append(Json.esc(r.videoId()))
         .append(",\"title\":").append(Json.esc(r.title()))
         .append(",\"author\":").append(Json.esc(r.author()))
         .append(",\"durationSeconds\":").append(r.durationSeconds())
         .append(",\"live\":").append(r.live())
         .append(",\"postLive\":").append(r.postLive())
         .append(",\"client\":").append(Json.esc(r.client()))
         .append(",\"loggedIn\":").append(r.loggedIn())
         .append(",\"formats\":[");
        for (int i = 0; i < r.formats().size(); i++) {
            FormatInfo f = r.formats().get(i);
            if (i > 0) b.append(',');
            b.append("{\"itag\":").append(f.itag())
             .append(",\"kind\":").append(Json.esc(f.kind()))
             .append(",\"container\":").append(Json.esc(f.container()))
             .append(",\"codec\":").append(Json.esc(f.codec()))
             .append(",\"width\":").append(f.width())
             .append(",\"height\":").append(f.height())
             .append(",\"fps\":").append(f.fps())
             .append(",\"bitrate\":").append(f.bitrate())
             .append(",\"audioLanguage\":").append(Json.esc(f.audioLanguage()))
             .append(",\"sabr\":").append(f.sabr()).append('}');
        }
        return b.append("]}").toString();
    }

    private String jobJson(DownloadJob j) {
        return "{\"id\":" + Json.esc(j.id())
                + ",\"state\":" + Json.esc(j.state().name())
                + ",\"videoId\":" + Json.esc(j.request().videoId())
                + ",\"client\":" + Json.esc(j.request().client())
                + ",\"quality\":" + Json.esc(j.request().quality())
                + ",\"container\":" + Json.esc(j.request().container())
                + ",\"videoItag\":" + j.request().videoItag()
                + ",\"audioItag\":" + j.request().audioItag()
                + ",\"title\":" + Json.esc(j.title())
                + ",\"bytesDownloaded\":" + j.bytesDownloaded()
                + ",\"bytesTotal\":" + j.bytesTotal()
                + ",\"progress\":" + j.progress()
                + ",\"outputFile\":" + Json.esc(j.outputFile())
                + ",\"errorCode\":" + Json.esc(j.errorCode())
                + ",\"errorMessage\":" + Json.esc(j.errorMessage())
                + ",\"createdAt\":" + Json.esc(j.createdAt().toString())
                + ",\"updatedAt\":" + Json.esc(j.updatedAt().toString())
                + "}";
    }

    private void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }
}

package com.qjt0409.sabrgateway.adapter;

import com.qjt0409.sabrgateway.core.Core.Json;
import com.qjt0409.sabrgateway.model.Models.PoTokenResult;
import com.qjt0409.sabrgateway.spi.Spi.EngineException;
import com.qjt0409.sabrgateway.spi.Spi.LoginSessionProvider;
import com.qjt0409.sabrgateway.spi.Spi.PoTokenProvider;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PoTokenProvider backed by the resident Node minter (minter/minter.mjs):
 * one headless Chromium + BotGuard minter kept alive as a child process,
 * JSON-lines protocol on stdin/stdout. The minter rebuilds itself on login
 * change, near integrity expiry, or mint failure; invalidate() forces it.
 *
 * Env: SABR_NODE_BIN (default "node"), SABR_MINTER_SCRIPT (default
 * adapter-pipepipe/minter/minter.mjs relative to the working directory).
 * CHROME_BIN and the token keys are read by the minter itself.
 */
public final class MinterClient implements PoTokenProvider {
    private final LoginSessionProvider session;
    private final AtomicLong ids = new AtomicLong();
    private Process process;
    private BufferedWriter stdin;
    private BufferedReader stdout;

    public MinterClient(LoginSessionProvider session) {
        this.session = session;
    }

    @Override
    public boolean wired() {
        return true;
    }

    private synchronized void ensureProcess() throws EngineException {
        if (process != null && process.isAlive()) {
            return;
        }
        String node = env("SABR_NODE_BIN", "node");
        String script = env("SABR_MINTER_SCRIPT",
                Path.of("adapter-pipepipe", "minter", "minter.mjs").toString());
        try {
            ProcessBuilder pb = new ProcessBuilder(node, script);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            process = pb.start();
            stdin = new BufferedWriter(new OutputStreamWriter(
                    process.getOutputStream(), StandardCharsets.UTF_8));
            stdout = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8));
            System.out.println("minter child process started: " + script);
        } catch (IOException e) {
            throw new EngineException("TOKEN_PROVIDER_FAILED",
                    "could not start minter process: " + e.getMessage(), e);
        }
    }

    private synchronized String request(String op, String videoId) throws EngineException {
        ensureProcess();
        long id = ids.incrementAndGet();
        StringBuilder req = new StringBuilder("{\"id\":").append(id)
                .append(",\"op\":").append(Json.esc(op));
        if (videoId != null) {
            req.append(",\"videoId\":").append(Json.esc(videoId));
        }
        String cookie = session == null ? null : session.cookieHeader();
        if (cookie != null && !cookie.isBlank()) {
            req.append(",\"cookieHeader\":").append(Json.esc(cookie));
        }
        req.append('}');
        try {
            stdin.write(req.toString());
            stdin.newLine();
            stdin.flush();
            String line = stdout.readLine();
            if (line == null) {
                process = null;
                throw new EngineException("TOKEN_PROVIDER_FAILED",
                        "minter process exited unexpectedly");
            }
            if (!line.contains("\"ok\":true")) {
                String error = Json.str(line, "error");
                throw new EngineException("TOKEN_MINT_FAILED",
                        error == null ? "minter returned an error" : error);
            }
            return line;
        } catch (IOException e) {
            process = null;
            throw new EngineException("TOKEN_PROVIDER_FAILED",
                    "minter communication failed: " + e.getMessage(), e);
        }
    }

    @Override
    public PoTokenResult playerPoToken(String videoId) throws EngineException {
        String line = request("mint", videoId);
        String visitorData = Json.str(line, "visitorData");
        String clientVersion = Json.str(line, "clientVersion");
        String token = Json.str(line, "playerPoToken");
        String userSessionId = Json.str(line, "userSessionId");
        if (visitorData == null || clientVersion == null || token == null) {
            throw new EngineException("TOKEN_MINT_FAILED",
                    "minter response missing token fields");
        }
        return new PoTokenResult(visitorData, clientVersion, token, userSessionId);
    }

    /** Invalidate the minter and mint a fresh token, returned as raw bytes
     *  for YoutubeSabrSession.setPoToken (attestation recovery). */
    public byte[] mintFreshTokenBytes(String videoId) throws EngineException {
        invalidate();
        PoTokenResult r = playerPoToken(videoId);
        return java.util.Base64.getUrlDecoder().decode(r.playerPoToken());
    }

    @Override
    public void invalidate() {
        try {
            if (process != null && process.isAlive()) {
                request("invalidate", null);
            }
        } catch (EngineException ignored) {
            // Next mint rebuilds anyway; a dead minter restarts on demand.
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}

package com.qjt0409.sabrgateway.spi;

import com.qjt0409.sabrgateway.model.Models.*;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Internal service-provider interfaces. The HTTP layer only talks to these,
 * so the PipePipe adapter (extractor + mweb + token + SABR) can be wired in
 * later without changing the public API other applications call.
 *
 * Mapping to PipePipe (see docs/PIPEPIPE-INTEGRATION.md):
 *   ExtractorEngine      <- PipePipeExtractor YoutubeStreamExtractor (mweb/SABR)
 *   LoginSessionProvider <- ServiceList.YouTube.setTokens + LoginSessions refresh
 *   PoTokenProvider      <- LocalDomPoTokenProvider (BotGuard in a DOM runtime)
 *   JsDecoder            <- WebViewJavaScriptDecoder (sig / n deobfuscation)
 *   SabrDownloadDriver   <- YoutubeSabrSession + SabrDownloader + ffmpeg muxer
 */
public final class Spi {
    private Spi() {}

    public static class EngineException extends Exception {
        public final String code;
        public EngineException(String code, String message) { super(message); this.code = code; }
        public EngineException(String code, String message, Throwable cause) {
            super(message, cause); this.code = code;
        }
    }

    /** Resolves a video to metadata + formats. Must honour the login session:
     *  logged-in requests are forced to the mweb client, mirroring PipePipe. */
    public interface ExtractorEngine {
        boolean wired();
        ResolveResult resolve(VideoRef ref, String client) throws EngineException;
    }

    /** Holds the YouTube cookie header. Values are never returned over HTTP. */
    public interface LoginSessionProvider {
        SessionStatus status();
        void setCookies(String cookieHeader) throws EngineException;
        void clear();
        /** Current cookie header for internal use, or null when anonymous. */
        String cookieHeader();
        /** Rotate short-lived session cookies (PipePipe: hidden WebView reload). */
        default void refresh() throws EngineException {
            throw new EngineException("SESSION_REFRESH_NOT_WIRED",
                    "session refresh provider is not wired yet");
        }
    }

    /** Mints PO tokens. PipePipe runs BotGuard in a WebView; the standalone
     *  service is expected to run it in headless Chromium behind this SPI. */
    public interface PoTokenProvider {
        boolean wired();
        PoTokenResult playerPoToken(String videoId) throws EngineException;
        void invalidate();
    }

    /** Runs player JS for signature / n-parameter deobfuscation. */
    public interface JsDecoder {
        boolean wired();
        String decode(String playerJs, String input) throws EngineException;
    }

    /** Drives one SABR download to a finished file. Implementations report
     *  progress through the callback and must stop when cancelled is set. */
    public interface SabrDownloadDriver {
        boolean wired();
        Path download(DownloadJob job, Path outputDir, AtomicBoolean cancelled,
                      Consumer<DownloadJob> progress) throws EngineException;
    }

    public interface DownloadJobStore {
        DownloadJob create(DownloadRequest request);
        DownloadJob get(String id);
        List<DownloadJob> list();
        void update(DownloadJob job);
        boolean delete(String id);
    }
}

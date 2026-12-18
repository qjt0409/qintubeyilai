package com.qjt0409.sabrgateway.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Wire models shared by the HTTP API and the internal SPI. Keep these stable:
 *  other applications code against them through the JSON API in openapi.yaml. */
public final class Models {
    private Models() {}

    public enum JobState { QUEUED, RESOLVING, DOWNLOADING, MUXING, COMPLETED, FAILED, CANCELLED }

    public record VideoRef(String videoId, String url) {}

    public record FormatInfo(
            int itag,
            String kind,            // video | audio | muxed
            String container,       // mp4 | webm | ...
            String codec,
            Integer width,
            Integer height,
            Integer fps,
            Long bitrate,
            String audioLanguage,
            boolean sabr) {}

    public record ResolveResult(
            String videoId,
            String title,
            String author,
            Long durationSeconds,
            boolean live,
            boolean postLive,
            String client,          // mweb | visionos | tv_samsung
            boolean loggedIn,
            List<FormatInfo> formats,
            Map<String, Object> extra) {}

    public record DownloadRequest(
            String videoId,
            String url,
            Integer videoItag,
            Integer audioItag,
            String quality,         // best | 2160p | 1440p | 1080p | 720p | 480p | audio
            String container,       // mkv | mp4 | webm | m4a | opus
            String outputName,
            String client) {}

    public record DownloadJob(
            String id,
            JobState state,
            DownloadRequest request,
            String title,
            long bytesDownloaded,
            Long bytesTotal,
            Double progress,        // 0..1, null when unknown (e.g. post-live)
            String outputFile,
            String errorCode,
            String errorMessage,
            Instant createdAt,
            Instant updatedAt) {

        public DownloadJob withState(JobState s, String code, String msg) {
            return new DownloadJob(id, s, request, title, bytesDownloaded, bytesTotal,
                    progress, outputFile, code, msg, createdAt, Instant.now());
        }
    }

    public record SessionStatus(
            boolean configured,
            boolean loggedIn,
            boolean hasLoginInfo,
            boolean hasSapisid,
            Instant updatedAt) {}

    /** Result of minting a PO token. Internal only: never exposed over HTTP. */
    public record PoTokenResult(
            String visitorData,
            String clientVersion,
            String playerPoToken,
            String userSessionId) {}
}

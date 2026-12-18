package com.qjt0409.sabrgateway.adapter;

import com.qjt0409.sabrgateway.model.Models.DownloadJob;
import com.qjt0409.sabrgateway.spi.Spi.EngineException;
import com.qjt0409.sabrgateway.spi.Spi.SabrDownloadDriver;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor;
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrFormatTimeline;
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo;
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrRequest;
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrSession;
import org.schabi.newpipe.extractor.services.youtube.sabr.exception.SabrAttestationException;
import org.schabi.newpipe.extractor.services.youtube.sabr.exception.SabrProtocolException;
import org.schabi.newpipe.extractor.services.youtube.sabr.media.SabrMediaSegment;
import org.schabi.newpipe.extractor.services.youtube.sabr.protocol.SabrStreamingResponseReader;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * SABR download driver: a server-side port of PipePipeClient's
 * SabrDownloader / SabrSegmentWriter / SabrRequestCoordinator /
 * SabrAttestationRetryHandler (normal VOD path; post-live and checkpoint
 * resume are not ported yet). Segments are written in sequence order to
 * per-track temp files, then muxed with ffmpeg stream copy.
 */
public final class SabrDriver implements SabrDownloadDriver {
    private static final int MAX_NO_PROGRESS_RESPONSES = 60;
    private static final int MAX_ATTESTATION_RETRIES = 3;
    private static final int MAX_PENDING_SEGMENTS = 64;
    private static final long MAX_PENDING_BYTES = 24L * 1024 * 1024;

    private final PipePipeEngine engine;
    private final MinterClient minter;

    public SabrDriver(PipePipeEngine engine, MinterClient minter) {
        this.engine = engine;
        this.minter = minter;
    }

    @Override
    public boolean wired() {
        return true;
    }

    private static final class Target {
        final YoutubeSabrInfo.Format format;
        final Path file;
        int nextWriteSequence = 1;
        boolean initializationWritten;
        byte[] initializationData;
        YoutubeSabrFormatTimeline timeline;
        final TreeMap<Integer, byte[]> pending = new TreeMap<>();
        long pendingBytes;

        Target(YoutubeSabrInfo.Format format, Path file) {
            this.format = format;
            this.file = file;
        }
    }

    @Override
    public Path download(DownloadJob job, Path outputDir, AtomicBoolean cancelled,
                         Consumer<DownloadJob> progress) throws EngineException {
        String videoId = job.request().videoId();
        StreamInfo info = engine.fetchStreamInfo(videoId, job.request().client());
        YoutubeSabrInfo sabrInfo = findSabrInfo(info);
        if (sabrInfo == null) {
            throw new EngineException("SABR_NOT_AVAILABLE",
                    "no SABR info in player response for " + videoId);
        }
        if (sabrInfo.isPostLive()) {
            throw new EngineException("POST_LIVE_NOT_SUPPORTED",
                    "post-live SABR download is not ported yet");
        }
        List<YoutubeSabrInfo.Format> selected = selectFormats(sabrInfo, job);
        long expectedBytes = selected.stream()
                .mapToLong(YoutubeSabrInfo.Format::getContentLength).sum();
        progress.accept(withProgress(job, info.getName(), 0, expectedBytes));

        Path workDir = outputDir.resolve(".sabr-" + job.id());
        try {
            Files.createDirectories(workDir);
            List<Target> targets = new ArrayList<>();
            for (int i = 0; i < selected.size(); i++) {
                targets.add(new Target(selected.get(i),
                        workDir.resolve("input-" + i + ".media")));
            }
            long[] written = {0};
            downloadSegments(sabrInfo, targets, cancelled, delta -> {
                written[0] += delta;
                progress.accept(withProgress(job, info.getName(), written[0],
                        expectedBytes));
            });
            if (cancelled.get()) {
                throw new EngineException("CANCELLED", "download cancelled");
            }
            Path out = outputPath(outputDir, job, info.getName());
            mux(targets, out, job.request().container());
            return out;
        } catch (EngineException e) {
            throw e;
        } catch (Exception e) {
            throw new EngineException("DOWNLOAD_FAILED",
                    "SABR download failed: " + rootMessage(e), e);
        } finally {
            deleteRecursively(workDir);
        }
    }

    private static DownloadJob withProgress(DownloadJob job, String title,
                                            long done, long total) {
        return new DownloadJob(job.id(),
                com.qjt0409.sabrgateway.model.Models.JobState.DOWNLOADING,
                job.request(), title, done, total > 0 ? total : null,
                total > 0 ? Math.min(1.0, (double) done / total) : null,
                null, null, null, job.createdAt(), java.time.Instant.now());
    }

    private static YoutubeSabrInfo findSabrInfo(StreamInfo info) {
        for (VideoStream v : info.getVideoOnlyStreams()) {
            if (v.getDeliveryMethodInfo() instanceof YoutubeSabrInfo s) return s;
        }
        for (AudioStream a : info.getAudioStreams()) {
            if (a.getDeliveryMethodInfo() instanceof YoutubeSabrInfo s) return s;
        }
        for (VideoStream v : info.getVideoStreams()) {
            if (v.getDeliveryMethodInfo() instanceof YoutubeSabrInfo s) return s;
        }
        return null;
    }

    private static List<YoutubeSabrInfo.Format> selectFormats(
            YoutubeSabrInfo info, DownloadJob job) throws EngineException {
        var req = job.request();
        List<YoutubeSabrInfo.Format> videos = info.getFormats().stream()
                .filter(YoutubeSabrInfo.Format::isVideo).toList();
        List<YoutubeSabrInfo.Format> audios = info.getFormats().stream()
                .filter(f -> f.isAudio() && !f.isDrc()).toList();
        List<YoutubeSabrInfo.Format> out = new ArrayList<>();
        boolean audioOnly = "audio".equals(req.quality());
        if (!audioOnly) {
            YoutubeSabrInfo.Format video = null;
            if (req.videoItag() != null) {
                video = videos.stream().filter(f -> f.getItag() == req.videoItag())
                        .findFirst().orElse(null);
                if (video == null) {
                    throw new EngineException("FORMAT_NOT_FOUND",
                            "video itag " + req.videoItag() + " not available");
                }
            } else {
                int maxHeight = switch (req.quality() == null ? "best" : req.quality()) {
                    case "2160p" -> 2160;
                    case "1440p" -> 1440;
                    case "1080p" -> 1080;
                    case "720p" -> 720;
                    case "480p" -> 480;
                    default -> Integer.MAX_VALUE;
                };
                boolean preferMp4 = "mp4".equals(req.container());
                video = videos.stream()
                        .filter(f -> f.getHeight() <= maxHeight)
                        .max(Comparator
                                .comparingInt(YoutubeSabrInfo.Format::getHeight)
                                .thenComparingInt(f -> preferMp4
                                        && f.getMimeType().contains("mp4") ? 1 : 0)
                                .thenComparingInt(YoutubeSabrInfo.Format::getBitrate))
                        .orElse(null);
                if (video == null) {
                    throw new EngineException("FORMAT_NOT_FOUND", "no video format");
                }
            }
            out.add(video);
        }
        YoutubeSabrInfo.Format audio = null;
        if (req.audioItag() != null) {
            audio = audios.stream().filter(f -> f.getItag() == req.audioItag())
                    .findFirst().orElse(null);
            if (audio == null) {
                throw new EngineException("FORMAT_NOT_FOUND",
                        "audio itag " + req.audioItag() + " not available");
            }
        } else if (!audios.isEmpty()) {
            boolean preferM4a = "mp4".equals(req.container())
                    || "m4a".equals(req.container());
            audio = audios.stream()
                    .max(Comparator
                            .comparingInt((YoutubeSabrInfo.Format f) -> preferM4a
                                    && f.getMimeType().contains("mp4") ? 1 : 0)
                            .thenComparingInt(YoutubeSabrInfo.Format::getBitrate))
                    .orElse(null);
        }
        if (audio != null) {
            out.add(audio);
        }
        if (out.isEmpty()) {
            throw new EngineException("FORMAT_NOT_FOUND", "no formats selected");
        }
        return out;
    }

    // ---- session loop (port of SabrDownloader.downloadSegments) ----

    private void downloadSegments(YoutubeSabrInfo info, List<Target> targets,
                                  AtomicBoolean cancelled,
                                  Consumer<Long> onBytes) throws Exception {
        YoutubeSabrSession session = new YoutubeSabrSession(info);
        byte[] poToken = info.getPoToken();
        if (poToken == null || poToken.length == 0) {
            throw new EngineException("SABR_NO_TOKEN",
                    "SABR info has no player PO token");
        }
        session.setPoToken(poToken);
        session.setInfoReloader((videoId, reloadToken) -> {
            try {
                return YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, reloadToken);
            } catch (Exception e) {
                return null;
            }
        });
        Coordinator coordinator = new Coordinator(session, info.getVideoId());
        List<OutputStream> outputs = new ArrayList<>();
        try {
            for (Target t : targets) {
                outputs.add(new FileOutputStream(t.file.toFile()));
            }
            SegmentWriter writer = new SegmentWriter(targets, outputs, onBytes);
            // preparation: initialization segments + timelines
            coordinator.request(
                    YoutubeSabrRequest.preparation(0L,
                            targets.stream().map(t -> t.format).toList()),
                    writer::accept,
                    () -> targets.stream().allMatch(t -> t.initializationWritten),
                    cancelled);
            int noProgress = 0;
            while (!isComplete(targets)) {
                if (cancelled.get()) {
                    throw new EngineException("CANCELLED", "download cancelled");
                }
                long playerTimeMs = targets.stream().mapToLong(t -> {
                    if (t.timeline == null) return 0L;
                    return t.nextWriteSequence <= t.timeline.getStartSequence()
                            ? t.timeline.getStartMs(t.timeline.getStartSequence())
                            : t.timeline.getEndMs(t.nextWriteSequence - 1);
                }).min().orElse(0L);
                List<YoutubeSabrRequest.Track> tracks = targets.stream()
                        .map(t -> YoutubeSabrRequest.Track.of(
                                t.format, t.timeline, t.nextWriteSequence - 1))
                        .toList();
                List<Integer> before = targets.stream()
                        .map(t -> t.nextWriteSequence).toList();
                coordinator.request(
                        YoutubeSabrRequest.playback(playerTimeMs, 1.0f, tracks),
                        writer::accept, null, cancelled);
                boolean progressed = false;
                for (int i = 0; i < targets.size(); i++) {
                    if (targets.get(i).nextWriteSequence > before.get(i)) {
                        progressed = true;
                    }
                }
                if (progressed) {
                    noProgress = 0;
                } else if (++noProgress >= MAX_NO_PROGRESS_RESPONSES) {
                    throw new EngineException("DOWNLOAD_STALLED",
                            "SABR download stalled: no sequence advanced after "
                                    + MAX_NO_PROGRESS_RESPONSES + " responses");
                } else {
                    Thread.sleep(250);
                }
            }
        } finally {
            for (OutputStream o : outputs) {
                try { o.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static boolean isComplete(List<Target> targets) {
        return targets.stream().allMatch(t -> t.pending.isEmpty()
                && t.timeline != null
                && t.nextWriteSequence > t.timeline.getEndSequence());
    }

    // ---- request coordinator (port of SabrRequestCoordinator) ----

    private final class Coordinator {
        private final YoutubeSabrSession session;
        private final String videoId;
        private int attestationRetries = MAX_ATTESTATION_RETRIES;
        private long backoffDeadlineNs;
        private long noProgressDeadlineNs;

        Coordinator(YoutubeSabrSession session, String videoId) {
            this.session = session;
            this.videoId = videoId;
        }

        void request(YoutubeSabrRequest request,
                     SabrStreamingResponseReader.SegmentConsumer consumer,
                     BooleanSupplier progressChecker,
                     AtomicBoolean cancelled) throws Exception {
            while (true) {
                if (cancelled.get()) {
                    throw new EngineException("CANCELLED", "download cancelled");
                }
                awaitBackoff();
                YoutubeSabrSession.RequestResult result;
                try {
                    result = session.requestOnce(request, segment -> {
                        attestationRetries = MAX_ATTESTATION_RETRIES;
                        consumer.accept(segment);
                    });
                } catch (SabrAttestationException e) {
                    prepareAttestationRetry(e);
                    continue;
                }
                boolean progress = progressChecker != null
                        ? progressChecker.getAsBoolean()
                        : result.getSegmentCount() > 0;
                updateEpisode(progress, result.getBackoffMs(), true);
                updateEpisode(progress, result.getBackoffMs(), false);
                if (progress) {
                    return;
                }
                if (!result.isDeferred()) {
                    sleep(250);
                }
            }
        }

        private void prepareAttestationRetry(SabrAttestationException cause)
                throws Exception {
            if (attestationRetries == 0) {
                minter.invalidate();
                throw cause;
            }
            attestationRetries--;
            session.resetProtocolState();
            session.setPoToken(minter.mintFreshTokenBytes(videoId));
        }

        private void awaitBackoff() throws IOException {
            while (true) {
                long remaining = session.getBackoffRemainingMs();
                if (remaining <= 0) return;
                checkBudget(backoffDeadlineNs, remaining, "continuous backoff");
                sleep(Math.min(remaining, 250));
            }
        }

        private void updateEpisode(boolean progress, long backoffMs,
                                   boolean backoff) throws IOException {
            if (progress) {
                if (backoff) backoffDeadlineNs = 0; else noProgressDeadlineNs = 0;
                if (backoff && backoffMs <= 0) return;
                if (!backoff) return;
            }
            long wait = backoff ? backoffMs : Math.max(backoffMs, 250);
            if (backoff && backoffMs <= 0) return;
            long deadline = backoff ? backoffDeadlineNs : noProgressDeadlineNs;
            if (deadline == 0) {
                deadline = System.nanoTime() + 30_000L * 1_000_000L;
                if (backoff) backoffDeadlineNs = deadline;
                else noProgressDeadlineNs = deadline;
                return;
            }
            checkBudget(deadline, wait,
                    backoff ? "continuous backoff" : "continuous no-progress");
        }

        private void checkBudget(long deadlineNs, long waitMs, String what)
                throws IOException {
            if (deadlineNs != 0
                    && waitMs * 1_000_000L > deadlineNs - System.nanoTime()) {
                throw new IOException("SABR " + what + " exceeded 30000ms");
            }
        }

        private void sleep(long ms) throws IOException {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted during SABR request");
            }
        }
    }

    // ---- segment writer (port of SabrSegmentWriter, VOD path) ----

    private static final class SegmentWriter {
        private final List<Target> targets;
        private final List<OutputStream> outputs;
        private final Consumer<Long> onBytes;

        SegmentWriter(List<Target> targets, List<OutputStream> outputs,
                      Consumer<Long> onBytes) {
            this.targets = targets;
            this.outputs = outputs;
            this.onBytes = onBytes;
        }

        void accept(SabrMediaSegment segment) throws SabrProtocolException {
            try {
                acceptOrThrow(segment);
            } catch (IOException e) {
                throw new SabrProtocolException(
                        "could not write temporary media: " + e.getMessage(), e);
            }
        }

        private void acceptOrThrow(SabrMediaSegment segment)
                throws IOException, SabrProtocolException {
            Target target = null;
            int index = -1;
            for (int i = 0; i < targets.size(); i++) {
                Target t = targets.get(i);
                if (t.format.getItag() == segment.getHeader().getItag()
                        && java.util.Objects.equals(t.format.getXtags(),
                                segment.getHeader().getXtags())) {
                    target = t;
                    index = i;
                    break;
                }
            }
            if (target == null) {
                segment.delete();
                return;
            }
            try {
                OutputStream out = outputs.get(index);
                if (segment.getHeader().isInitSegment()) {
                    writeInit(target, out, segment.getData());
                } else {
                    writeMedia(target, out, segment);
                }
            } finally {
                segment.delete();
            }
        }

        private void writeInit(Target t, OutputStream out, byte[] data)
                throws IOException, SabrProtocolException {
            if (t.initializationWritten) return;
            out.write(data);
            t.initializationWritten = true;
            t.initializationData = data;
            t.timeline = YoutubeSabrFormatTimeline.parse(t.format, data);
            onBytes.accept((long) data.length);
            if (t.timeline != null) {
                flushPending(t, out);
            }
        }

        private void writeMedia(Target t, OutputStream out,
                                SabrMediaSegment segment) throws IOException {
            int sequence = segment.getHeader().getSequenceNumber();
            if (sequence < t.nextWriteSequence) return;
            if (!t.initializationWritten || sequence > t.nextWriteSequence) {
                cachePending(t, sequence, segment.getData());
                return;
            }
            try (var in = segment.openStream()) {
                in.transferTo(out);
            }
            t.nextWriteSequence++;
            onBytes.accept((long) segment.getLength());
            flushPending(t, out);
        }

        private void flushPending(Target t, OutputStream out) throws IOException {
            byte[] pending;
            while ((pending = t.pending.remove(t.nextWriteSequence)) != null) {
                t.pendingBytes = Math.max(0, t.pendingBytes - pending.length);
                out.write(pending);
                t.nextWriteSequence++;
                onBytes.accept((long) pending.length);
            }
        }

        private void cachePending(Target t, int sequence, byte[] data)
                throws IOException {
            byte[] previous = t.pending.put(sequence, data);
            if (previous != null) t.pendingBytes -= previous.length;
            t.pendingBytes += data.length;
            if (t.pending.size() > MAX_PENDING_SEGMENTS
                    || t.pendingBytes > MAX_PENDING_BYTES) {
                throw new IOException("SABR download stalled while writing itag "
                        + t.format.getItag() + ": " + t.pending.size()
                        + " pending segments, " + t.pendingBytes + " bytes");
            }
        }
    }

    // ---- mux + output naming ----

    private static Path outputPath(Path dir, DownloadJob job, String title) {
        String container = job.request().container() == null
                ? "mkv" : job.request().container();
        String base = job.request().outputName();
        if (base == null || base.isBlank()) {
            base = (title == null ? job.request().videoId() : title)
                    .replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (base.length() > 120) base = base.substring(0, 120).trim();
            if (base.isEmpty()) base = job.request().videoId();
        }
        base = base.replaceAll("\\.(mkv|mp4|webm|m4a|opus)$", "");
        Path out = dir.resolve(base + "." + container);
        int n = 2;
        while (Files.exists(out)) {
            out = dir.resolve(base + " (" + n++ + ")." + container);
        }
        return out;
    }

    private static void mux(List<Target> targets, Path out, String container)
            throws Exception {
        String ffmpeg = System.getenv().getOrDefault("SABR_FFMPEG_BIN", "ffmpeg");
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y", "-v", "error"));
        for (Target t : targets) {
            cmd.add("-i");
            cmd.add(t.file.toString());
        }
        cmd.addAll(List.of("-map", "0"));
        if (targets.size() > 1) {
            cmd.addAll(List.of("-map", "1"));
        }
        cmd.addAll(List.of("-c", "copy"));
        if ("mp4".equals(container) || "m4a".equals(container)) {
            cmd.addAll(List.of("-movflags", "+faststart"));
        }
        cmd.add(out.toString());
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String log = new String(proc.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        if (proc.waitFor() != 0 || !Files.exists(out)) {
            throw new EngineException("MUX_FAILED",
                    "ffmpeg mux failed: " + log.strip().lines()
                            .reduce((a, b) -> b).orElse("unknown error"));
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}

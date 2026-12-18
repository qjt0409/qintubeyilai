package com.qjt0409.sabrgateway.adapter;

import com.qjt0409.sabrgateway.model.Models.FormatInfo;
import com.qjt0409.sabrgateway.model.Models.PoTokenResult;
import com.qjt0409.sabrgateway.model.Models.ResolveResult;
import com.qjt0409.sabrgateway.model.Models.VideoRef;
import com.qjt0409.sabrgateway.spi.Spi.EngineException;
import com.qjt0409.sabrgateway.spi.Spi.ExtractorEngine;
import com.qjt0409.sabrgateway.spi.Spi.LoginSessionProvider;
import com.qjt0409.sabrgateway.spi.Spi.PoTokenProvider;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.services.youtube.YoutubeApiDecoder;
import org.schabi.newpipe.extractor.services.youtube.YoutubePoTokenResult;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ExtractorEngine on PipePipeExtractor. Resolve is serialized because the
 * extractor keeps the player client and login tokens in static state;
 * the gateway forces mweb when logged in, mirroring PipePipe.
 *
 * Sig/n deobfuscation runs locally via LocalJsDecoder (EJS solver in
 * Node); the extractor's api.pipepipe.dev fallback only fires if the
 * local decoder throws.
 */
public final class PipePipeEngine implements ExtractorEngine {
    private final LoginSessionProvider session;
    private final PoTokenProvider tokenProvider;
    private final LocalJsDecoder jsDecoder;
    private boolean initialized;

    public PipePipeEngine(LoginSessionProvider session, PoTokenProvider tokenProvider,
                          LocalJsDecoder jsDecoder) {
        this.session = session;
        this.tokenProvider = tokenProvider;
        this.jsDecoder = jsDecoder;
    }

    @Override
    public boolean wired() {
        return true;
    }

    private void ensureInit() {
        if (initialized) {
            return;
        }
        NewPipe.init(Downloaders.fromEnv());
        YoutubeApiDecoder.setLocalDecoder(jsDecoder);
        NewPipe.setYoutubePoTokenResolver(videoId -> {
            try {
                PoTokenResult r = tokenProvider.playerPoToken(videoId);
                return new YoutubePoTokenResult(r.visitorData(), r.clientVersion(),
                        r.playerPoToken(), r.userSessionId());
            } catch (EngineException e) {
                throw new IllegalStateException("PO token mint failed: " + e.getMessage(), e);
            }
        });
        initialized = true;
    }

    /** Fetch raw StreamInfo (SABR info rides in stream deliveryMethodInfo).
     *  Synchronized only for the fetch; downloads run outside this lock. */
    public synchronized StreamInfo fetchStreamInfo(String videoId, String client)
            throws EngineException {
        ensureInit();
        boolean loggedIn = session.status().loggedIn();
        ServiceList.YouTube.setTokens(loggedIn ? session.cookieHeader() : null);
        NewPipe.setYoutubePlayerClient(client);
        try {
            return StreamInfo.getInfo("https://www.youtube.com/watch?v=" + videoId);
        } catch (Exception e) {
            throw new EngineException("RESOLVE_FAILED",
                    "extractor resolve failed: " + rootMessage(e), e);
        }
    }

    @Override
    public ResolveResult resolve(VideoRef ref, String client)
            throws EngineException {
        boolean loggedIn = session.status().loggedIn();
        StreamInfo info = fetchStreamInfo(ref.videoId(), client);
        List<FormatInfo> formats = new ArrayList<>();
        for (VideoStream v : info.getVideoOnlyStreams()) {
            formats.add(videoFormat(v, "video"));
        }
        for (VideoStream v : info.getVideoStreams()) {
            formats.add(videoFormat(v, "muxed"));
        }
        for (AudioStream a : info.getAudioStreams()) {
            formats.add(new FormatInfo(
                    a.getItag(), "audio",
                    a.getFormat() == null ? null : containerOf(a.getFormat().getName()),
                    a.getCodec(), null, null, null,
                    (long) a.getBitrate(), a.getAudioLocale(),
                    a.getDeliveryMethod() == DeliveryMethod.SABR));
        }
        StreamType type = info.getStreamType();
        return new ResolveResult(
                ref.videoId(), info.getName(), info.getUploaderName(),
                info.getDuration() > 0 ? info.getDuration() : null,
                type == StreamType.LIVE_STREAM,
                type == StreamType.POST_LIVE_STREAM,
                client, loggedIn, formats,
                Map.of("viewCount", info.getViewCount(),
                        "streamType", String.valueOf(type)));
    }

    private static FormatInfo videoFormat(VideoStream v, String kind) {
        return new FormatInfo(
                v.getItag(), kind,
                v.getFormat() == null ? null : containerOf(v.getFormat().getName()),
                v.getCodec(),
                v.getWidth() > 0 ? v.getWidth() : null,
                v.getHeight() > 0 ? v.getHeight() : null,
                v.getFps() > 0 ? v.getFps() : null,
                (long) v.getBitrate(), null,
                v.getDeliveryMethod() == DeliveryMethod.SABR);
    }

    private static String containerOf(String formatName) {
        String n = formatName.toLowerCase();
        if (n.contains("webm")) return "webm";
        if (n.contains("m4a")) return "m4a";
        if (n.contains("mpeg-4") || n.contains("mp4")) return "mp4";
        return n;
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}

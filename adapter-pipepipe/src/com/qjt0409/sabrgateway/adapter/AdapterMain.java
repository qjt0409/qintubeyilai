package com.qjt0409.sabrgateway.adapter;

import com.qjt0409.sabrgateway.api.HttpApiServer;
import com.qjt0409.sabrgateway.core.Core.Config;
import com.qjt0409.sabrgateway.core.Core.FileLoginSession;
import com.qjt0409.sabrgateway.core.Core.GatewayService;

import java.nio.file.Files;

/**
 * Gateway entry point with the PipePipe adapter wired: resident PO token
 * minter + extractor resolve + SABR download driver + local JS decoder.
 */
public final class AdapterMain {
    public static void main(String[] args) throws Exception {
        Config config = Config.fromEnv();
        Files.createDirectories(config.dataDir());
        Files.createDirectories(config.downloadDir());

        FileLoginSession session = new FileLoginSession(config.dataDir());
        MinterClient minter = new MinterClient(session);
        LocalJsDecoder jsDecoder = new LocalJsDecoder(config.dataDir());
        PipePipeEngine engine = new PipePipeEngine(session, minter, jsDecoder);
        SabrDriver driver = new SabrDriver(engine, minter);

        GatewayService svc = new GatewayService(
                config,
                engine,                 // ExtractorEngine (PipePipe, mweb)
                driver,                 // SabrDownloadDriver (SABR session + ffmpeg)
                session,
                minter,                 // PoTokenProvider (resident Chromium)
                jsDecoder);             // JsDecoder (local EJS solver in Node)

        new HttpApiServer(svc).start();
        Thread.currentThread().join();
    }
}

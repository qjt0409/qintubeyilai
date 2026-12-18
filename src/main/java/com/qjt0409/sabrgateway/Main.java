package com.qjt0409.sabrgateway;

import com.qjt0409.sabrgateway.api.HttpApiServer;
import com.qjt0409.sabrgateway.core.Core.*;

import java.nio.file.Files;

/**
 * Entry point. Wiring point for the real PipePipe adapter: replace
 * NotWiredEngine with the extractor/token/SABR implementations behind the
 * same SPI and nothing else (API, jobs, session) has to change.
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        Config config = Config.fromEnv();
        Files.createDirectories(config.dataDir());
        Files.createDirectories(config.downloadDir());

        NotWiredEngine engine = new NotWiredEngine();
        GatewayService svc = new GatewayService(
                config,
                engine,                 // ExtractorEngine
                engine,                 // SabrDownloadDriver
                new FileLoginSession(config.dataDir()),
                engine,                 // PoTokenProvider
                engine);                // JsDecoder

        new HttpApiServer(svc).start();
        Thread.currentThread().join();
    }
}

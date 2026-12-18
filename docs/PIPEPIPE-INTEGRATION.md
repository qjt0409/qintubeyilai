# PipePipe 适配层接入说明

基线：InfinityLoop1308/PipePipe 主线 `8f8ec7aa`（2026-12-18），含
PipePipeClient / PipePipeExtractor 两个子模块。以下映射来自对该版本的
只读源码核查；接入时以当时最新主线为准重新核对签名。

## 为什么不能只搬 extractor

PO token 生成和 sig/n JS 解码在客户端层，extractor 只留了回调口：
`NewPipe.setYoutubePoTokenResolver(...)`、`YoutubeApiDecoder.setLocalDecoder(...)`。
所以适配层 = extractor 芯 + 客户端三件套的等价实现（Downloader、WebView
运行时、JS 解码器），其中 WebView 换成无头 Chromium。

## 组件 → SPI 映射

| 本服务 SPI | PipePipe 来源 | 接入要点 |
|---|---|---|
| `ExtractorEngine` | PipePipeExtractor `YoutubeStreamExtractor`（`fetchMwebJsonPlayer` / `buildSabrInfoFromPlayerResponse`） | Java 25 toolchain；依赖 nanojson/jsoup/protobuf/okhttp/brotli/bouncycastle 等（见 extractor/build.gradle）；`NewPipe.init(downloader, localization, country)` 后 `setYoutubePlayerClient("mweb")` |
| `LoginSessionProvider` | `ServiceList.YouTube.setTokens(cookie)` + `YoutubeParsingHelper.addLoggedInHeaders` + 客户端 `LoginSessions` | cookie 注入后 extractor 自动加 `Cookie` + `SAPISIDHASH/1PHASH/3PHASH`（带 userSession 时 `_u` 后缀）+ `X-Origin` + `DNT`；`refresh()` 对应隐藏 WebView 重载轮换 cookie，校验 `LOGIN_INFO` + SAPISID 家族 + attestation challenge，连续 2 次失效才登出；登录变更必须 `PoTokenProvider.invalidate()`（接口层已做） |
| `PoTokenProvider` | 客户端 `LocalDomPoTokenProvider` + `YoutubePageAttestationBootstrap` + `assets/sabr_po_token.js` | 带登录 cookie 抓 `youtube.com/?app=desktop&persist_app=1`（匿名用 `PREF=hl=en&gl=US&app=desktop`），解析 `ytcfg.set` 与 `window.ytAtN` 的 BotGuard challenge，取 WEB 的 `clientVersion/visitorData/DATASYNC_ID/USER_SESSION_ID` 和绑定类型（content 绑 videoId / session 绑 DATASYNC_ID，匿名绑 visitorData）；在无头 Chromium 里跑 BotGuard 解释器 → `jnn-pa.googleapis.com` `GenerateIT` 换 integrity token → 建 minter 按需铸 token；带过期（提前 60s）与失效重建。注意 WEB 的 visitorData/clientVersion 直接塞进 MWEB 请求体 |
| `JsDecoder` | 客户端 `WebViewJavaScriptDecoder` + `SharedWebViewRuntime` | 同一个无头 Chromium 实例复用；extractor 侧 `YoutubeJavaScriptPlayerManager.deobfuscateBatch` 处理 sig/n，`serverAbrStreamingUrl` 的 n 参数也要解 |
| `SabrDownloadDriver` | extractor `YoutubeSabrSession` + 客户端 `SabrDownloader` / `SabrRequestCoordinator` / `SabrAttestationRetryHandler` / `SabrSegmentWriter` / `SabrFfmpegMuxer` / checkpoint | SABR 格式无直链（`DeliveryMethod.SABR`）；session 管 reload 热换（新 streaming URL/ustreamer config/PO token）和 attestation 重试（重新铸 token）；分段写入 + ffmpeg 合并；断点 checkpoint 可选；进度回调映射到 `DownloadJob.bytesDownloaded/progress`，post-live 无总长时 progress 给 null |

## mweb 请求要点（extractor 已实现，适配层不用重写）

- `clientName=MWEB`，iPad Safari UA，请求头 `X-YouTube-Client-Name: 2`
- 请求体含 `visitorData`、`clientVersion`、
  `serviceIntegrityDimensions.poToken`、`signatureTimestamp`、`cpn`
- 登录态强制 mweb；未登录 visionos / tv_samsung / mweb（接口层
  `GatewayService.effectiveClient` 已按此规则收口）

## 接入步骤

1. 适配层单独成模块（建议 `adapter-pipepipe/`，Java 25），依赖
   PipePipeExtractor（JitPack `com.github.InfinityLoop1308.PipePipeExtractor`
   或子模块源码），实现上面 5 个 SPI；本服务核心保持 JDK 17 无依赖。
2. 无头 Chromium 运行时：一个常驻实例同时供 BotGuard 和 JS 解码，
   对应客户端 `SharedWebViewRuntime` 的角色；cookie 注入 Chromium
   上下文与 extractor 两边保持一致。
3. `Main.java` 把 `NotWiredEngine` 换成适配层实现，
   `capabilities` 的 `*Wired` 字段随之变 true，公开接口不变。
4. 验证顺序：匿名 resolve → 登录注入后 resolve（确认 mweb）→
   单格式 SABR 下载 → 音视频合并 → attestation/reload 触发时能自愈 →
   session refresh 轮换后仍登录。
5. 发布注意 GPL-3：分发时带 PipePipe 与本服务对应源码。

## 已知风险

- ~~BotGuard 对无头环境敏感~~ **已验证（2026-12-19）**：
  chrome-headless-shell 159 + CDP 空白 youtube.com 源页 + PipePipe 的
  `sabr_po_token.js`，匿名 CONTENT 绑定完整跑通（bootstrap →
  BotGuard → GenerateIT 200 → minter → 两枚 97 字节 token，
  integrity TTL 43200s）。探针在 `adapter-pipepipe/token-probe/`。
  登录态（session 绑定）尚未验证，需要真实 cookie 注入后复测。
  剩余风险是 YouTube 策略变化时 bootstrap 解析跟版。
- extractor 要求 Java 25，部署镜像用 temurin 25（Dockerfile 已按 25 写）。
- YouTube 侧策略变化（绑定类型、client 版本）会让 bootstrap 解析失效，
  `YoutubePageAttestationBootstrap` 的解析逻辑要能快速跟版。

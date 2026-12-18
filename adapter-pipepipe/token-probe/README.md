# token-probe

验证无头 Chromium 能否按 PipePipe 的路子铸 YouTube PO token——这是整个
适配层最不确定的一环，先于 extractor/SABR 接入单独验证。

流程与 PipePipeClient `LocalDomPoTokenProvider` 的匿名路径一致：

1. 用浏览器自身 UA + `PREF=hl=en&gl=US&app=desktop` cookie 抓
   `youtube.com/?app=desktop&persist_app=1`（设 `SABR_COOKIE_HEADER`
   则用登录 cookie）
2. 解析 `ytcfg.set` + `window.ytAtN` 的 BotGuard challenge
   （`YoutubePageAttestationBootstrap.kt` 的 JS 移植）
3. 在 youtube.com 源的空白页（CDP 拦截文档请求回空白页）注入
   `sabr_po_token.js`，跑 BotGuard 拿 botguardResponse
4. `GenerateIT` 换 integrity token
5. 建 minter 铸 token，只报告字节数和 sha256 前缀，不打印 token 本身

UA 处理与 PipePipe 同理：声明的浏览器必须和引擎一致，只把
headless-shell 的 `HeadlessChrome` 标记换成 `Chrome`（对应 PipePipe
去掉 WebView 的 `wv` 标记）。

运行（需要 Node 22+、chrome-headless-shell 或 Chromium）：

```bash
CHROME_BIN=/path/to/chrome-headless-shell \
SABR_GOOGLE_API_KEY=... SABR_REQUEST_KEY=... \
node token-probe.mjs
# 成功输出最后一行 PROBE_OK
```

`sabr_po_token.js` 已按 GPL-3 带出处 vendoring 在本目录。
API key / request key 不在本仓库存放：用环境变量传入，或设
`PIPEPIPE_PROVIDER_KT` 指向 PipePipe 的 `LocalDomPoTokenProvider.kt`
让探针自己读。设 `SABR_COOKIE_HEADER` 则用登录 cookie 跑 session 绑定。

已验证（2026-12-19，匿名）：chrome-headless-shell 159，CONTENT 绑定，
GenerateIT 200，integrity token 72 字节 / TTL 43200s，两个 videoId
各铸一枚 97 字节 PO token。正式适配层会把这条链收进常驻 Chromium
实例（对应 `SharedWebViewRuntime`），通过 `PoTokenProvider` SPI
供网关调用。

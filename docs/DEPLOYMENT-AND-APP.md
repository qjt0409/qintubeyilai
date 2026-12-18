# 两种弄法：Docker 部署 / 引擎进 App

路线 A（网关 Docker 跑路由器）和路线 B（引擎进 QinTube App）的
详细实施步骤。接口契约见 [API.md](API.md)，两种路线共用同一套
字段与错误码，UI 层可复用。

---

## 路线 A：Docker 怎么弄

### A1. 镜像里装什么

| 组件 | 用途 | 来源 |
|---|---|---|
| JDK 25 (JRE) | 跑网关 + extractor + 下载驱动 | eclipse-temurin:25-jre |
| Node 22+ | 常驻 minter / EJS 解码器子进程 | nodejs 官方包 |
| chrome-headless-shell | 无头 Chromium，BotGuard 铸 PO token | @puppeteer/browsers 下载，固定版本 |
| ffmpeg | 音视频 stream copy 合并 | apt |
| 网关核心 + 适配层 class | 本仓库 build-adapter.sh 产物 | 构建阶段编译 |
| PipePipeExtractor 源码 | 编译期依赖（运行时不需要源码） | 构建阶段 clone 指定 commit |

多阶段构建：

```dockerfile
# ---- build stage ----
FROM eclipse-temurin:25-jdk AS build
# 装 curl/git，clone PipePipeExtractor 到固定 commit
# 跑 adapter-pipepipe/build-adapter.sh（拉依赖 jar、Wire 生成、javac）
# ---- runtime stage ----
FROM eclipse-temurin:25-jre
# apt 装 nodejs ffmpeg；下载 chrome-headless-shell 到 /opt/chrome
# COPY 网关 class + libs + adapter-pipepipe/{minter,decoder,ejs,token-probe}
# 非 root 用户运行；HEALTHCHECK curl /healthz
```

要点：

- extractor 固定 commit（基线 PipePipe 主线 `8f8ec7aa` 的子模块
  `58b8f946`），升级时改 Dockerfile 里的 ARG 并重跑验证。
- token 的两个 key（`SABR_GOOGLE_API_KEY` / `SABR_REQUEST_KEY`）
  **不进镜像**，运行时环境变量注入。
- JVM 限堆 `-Xmx256m`，Chromium 由 minter 以
  `--disable-dev-shm-usage --no-sandbox` 启动（容器内）。

### A2. docker-compose（路由器上）

```yaml
services:
  sabr-gateway:
    image: ghcr.io/qjt0409/qintubeyilai:latest   # 或本地 build
    container_name: sabr-gateway
    restart: unless-stopped
    ports:
      - "${SABR_BIND:-127.0.0.1}:18765:18765"  # 默认只绑本机；局域网访问设 SABR_BIND=路由器IP
    environment:
      SABR_HOST: 0.0.0.0
      SABR_PORT: "18765"
      SABR_API_KEY: 改成你的key
      SABR_GOOGLE_API_KEY: ...
      SABR_REQUEST_KEY: ...
      SABR_DATA_DIR: /data
      SABR_DOWNLOAD_DIR: /downloads
      CHROME_BIN: /opt/chrome/chrome-headless-shell
      JAVA_TOOL_OPTIONS: -Xmx256m
    volumes:
      - ./data:/data           # cookie、player 缓存（0600）
      - /mnt/sdb2/youtube:/downloads
    mem_limit: 1g
```

构建方式二选一：

1. **GitHub Actions 构建推 GHCR**（推荐）：仓库加 workflow，
   push 后自动 build 镜像，路由器 `docker compose pull && up -d`
   升级。注意 workflow 文件需仓库所有者在网页端确认权限。
2. 路由器本地 `docker compose build`：J1900 编译 extractor 约
   几分钟，能跑但升级慢。

### A3. 部署与验证

```bash
docker compose up -d
curl http://10.0.1.1:18765/healthz
curl -H 'X-Api-Key: 你的key' http://10.0.1.1:18765/api/v1/capabilities
# 四个 *Wired 全 true 才算完整引擎
curl -X POST -H 'X-Api-Key: 你的key' \
  -d '{"videoId":"dQw4w9WgXcQ","client":"mweb"}' \
  http://10.0.1.1:18765/api/v1/resolve
```

登录态：在局域网注入 cookie（只走 LAN，不要发聊天/日志）：

```bash
curl -X PUT -H 'X-Api-Key: 你的key' -H 'Content-Type: application/json' \
  -d '{"cookieHeader":"LOGIN_INFO=...; SAPISID=...; ..."}' \
  http://10.0.1.1:18765/api/v1/session/cookies
curl -H 'X-Api-Key: 你的key' http://10.0.1.1:18765/api/v1/session
# loggedIn:true 后 resolve 应返回 client:mweb、loggedIn:true，
# 网关日志 minter binding 应为 SESSION（匿名时是 CONTENT）
```

### A4. QinTube 怎么接（路线 A）

两种接法，任选：

1. **改 relay 服务端**：现有 QinTube relay（8765）收到请求后，
   不再调 yt-dlp，改调网关 `/api/v1/resolve` + `/downloads`，
   把结果转回 App 原有协议。App 不用改版。relay 与网关同在
   路由器，`http://127.0.0.1:18765` 直连。
2. **App 直调网关**：QinTube 设置里加网关地址 + API key，
   按 [API.md](API.md) 的流程调；relay 可退役。cookie 注入做成
   App 内页面（WebView 登录抓取后 PUT 到网关）。

内存：实测总 RSS 约 663MB（见 README），`mem_limit: 1g` 留余量；
路由器内存紧张时先给 JVM 限堆、再考虑 minter 空闲退出优化。

---

## 路线 B：进 App 怎么弄

目标：QinTube App 内嵌引擎，单机闭环。组件对照：

| 网关组件 | App 实现 | 说明 |
|---|---|---|
| 无头 Chromium + minter.mjs | WebView + sabr_po_token.js | PipePipe 原生路子，JS 原样复用 |
| Node EJS 解码器 | WebView 跑 EJS solver | assets/ejs 原样进 App assets |
| Java extractor | 源码编进 App | PipePipeExtractor 是 Java，Android 可编 |
| SabrDriver 下载驱动 | Java 平移 | 会话/协调器/writer 逻辑不变 |
| ffmpeg 合并 | MediaMuxer（mp4/m4a）或 ffmpeg-kit（mkv） | 见 B5 |
| cookie 文件注入 | WebView 登录抓 cookie | 见 B4 |
| HTTP 接口层 | App 内部门面类 | 字段与 API.md 一致，UI 共用 |

### B1. 工程结构

```
app/src/main/java/.../sabr/
  SabrEngine.java        门面：resolve / download / session，字段同 API.md
  WebViewMinter.java     PO token：bootstrap + BotGuard + GenerateIT + minter
  WebViewJsDecoder.java  sig/n：EJS solver + player 缓存
  SabrDriver.java        下载驱动（网关版平移，去 ffmpeg 调用）
  LoginManager.java      WebView 登录、cookie 存取、保活轮换
app/src/main/assets/
  sabr_po_token.js       vendored 自 PipePipeClient
  ejs/yt.solver.*.js     vendored 自 PipePipeClient assets
extractor/               PipePipeExtractor 源码（git submodule 或 vendoring）
```

依赖：extractor 的依赖（nanojson/jsoup/okhttp/protobuf 等）走
Gradle 正常引入；Wire 生成代码在构建期生成。注意 extractor 要求
Java 25 toolchain，Android 工程需确认 AGP/JDK 组合能编（PipePipe
本身就是这么编的，照它的 build 配置抄）。

### B2. WebView 铸 token（WebViewMinter）

照 PipePipe `LocalDomPoTokenProvider` + `YoutubePageAttestationBootstrap`
移植，流程与网关 minter.mjs 一致，只是运行环境换 WebView：

1. 带登录 cookie（或匿名 PREF）抓 `youtube.com/?app=desktop&persist_app=1`，
   解析 ytcfg/ytAtN 里的 BotGuard challenge、clientVersion、
   visitorData、DATASYNC_ID、绑定类型。
2. 隐藏 WebView 以 `https://www.youtube.com/` 为 base URL 加载
   空白页，注入 bridge + `sabr_po_token.js` 跑 BotGuard。
3. 调 GenerateIT 换 integrity token（TTL 12 小时），建 minter。
4. 按 videoId（CONTENT 绑定）或 DATASYNC_ID（登录 SESSION 绑定）
   铸 token，回调给 extractor：
   `NewPipe.setYoutubePoTokenResolver(...)`。
5. 生命周期：minter 常驻单例；登录变更、integrity 临过期、
   attestation 被拒时失效重建（与网关版同一套策略）。

UA 必须与 WebView 引擎一致，去掉 `wv` 标记（PipePipe 同款处理）。

### B3. WebView 解码（WebViewJsDecoder）

照 PipePipe `WebViewJavaScriptDecoder` 移植，网关版
`LocalJsDecoder` 已验证同一套逻辑：

1. embed 页（youtube-nocookie 优先）找 playerId，iframe_api 兜底。
2. 下载 base.js 落盘缓存 24 小时，提取 signatureTimestamp。
3. WebView 加载 `assets/ejs/yt.solver.lib/core`，player 预处理
   一次提取 sig/n 函数，之后批量解码毫秒级。
4. `YoutubeApiDecoder.setLocalDecoder(decoder)` 注入，远程回退
   只在本地抛错时触发。

WebView 可与 B2 共用一个隐藏实例（PipePipe 的 SharedWebViewRuntime
就是这么做的），省内存。

### B4. 登录（LoginManager）

1. App 内 WebView 打开 YouTube 登录页，用户正常登录。
2. 登录成功后从 CookieManager 读 youtube.com 的 cookie，
   校验含 `LOGIN_INFO` + SAPISID 家族，存 App 私有存储。
3. 注入 extractor：`ServiceList.YouTube.setTokens(cookieHeader)`；
   登录态强制 mweb。
4. 保活：照 PipePipe `LoginSessions`，每 24 小时隐藏 WebView
   轮换短期 cookie，连续 2 次失效才登出。
5. cookie 只存手机本地，不上传、不打日志。

### B5. 下载与合并

- 下载驱动平移网关版 `SabrDriver`：SABR 会话、请求协调器
  （backoff/无进展预算）、segment 按序写入、attestation 重试、
  player reload 热换，逻辑不变；临时文件放 App cache 目录。
- 合并：mp4/m4a 用 Android `MediaMuxer` stream copy（零依赖）；
  要 mkv/webm 容器则引 ffmpeg-kit（体积 +20MB 上下）或只提供
  mp4/m4a 两种容器。建议先只做 mp4/m4a，够用再加。
- 后台下载：前台服务 + 通知栏进度；任务状态存本地，App 被杀
  后可恢复列表（断点续传 checkpoint 后续再加）。
- 存储：成品写 MediaStore（Download/QinTube），相册/文件管理器
  可见。

### B6. UI 流程

```
设置页：登录状态 / 登录退出按钮 / 默认清晰度 / 容器
首页：粘贴链接 → resolve → 标题 + 格式列表（清晰度/编码/大小估算）
      → 选格式下载 → 任务列表（进度/取消/打开文件）
```

字段与 [API.md](API.md) 的 resolve/downloads 响应一致，路线 A 的
App 直调版与路线 B 共用同一套 UI 与模型类，区别只在数据来源
（HTTP vs 本地引擎）。

### B7. 验收标准

- 匿名：resolve 出格式、音频与 480p 下载完成、文件可播放。
- 登录：WebView 登录后 resolve 走 mweb、minter binding=SESSION、
  下载完成；杀 App 重进登录态还在。
- 内存：播放/下载时 App PSS 与 PipePipe 同量级（150–300MB）。
- 断网/风控：错误码与 API.md 一致，UI 有明确提示不崩溃。

---

## 顺序建议

1. 先路线 A：打包镜像 → 路由器部署 → 局域网注入 cookie 验登录态
   → QinTube relay 或 App 直调。引擎已跑通，这条最快落地。
2. 再路线 B：拿到 QinTube 源码后按 B1–B6 移植，复用同一套
   协议逻辑与验收标准。

# qintubeyilai — QinTube 依赖 · YouTube SABR 网关

独立的 YouTube SABR 网关服务（内部代号 `sabr-gateway`）：把
[PipePipe](https://github.com/InfinityLoop1308/PipePipe) 的**提取器芯、
登录注入 + mweb、PO token 生成、SABR 下载驱动**收进一个服务里，对外只
暴露稳定的 HTTP JSON 接口（`/api/v1`）。QinTube、MyWrtHub 或任何脚本
直接调用这个接口即可，不用各自再搬一遍 YouTube 协议，也不用各自维护
BotGuard / SABR 的跟版。

> 一句话：**其他应用只认接口，协议脏活都在这个服务里。**

## 为什么做这个

- YouTube 现在对未登录/无 PO token 的请求越来越严（`Sign in to confirm
  you're not a bot`），yt-dlp 无 cookie 时经常被拦。
- PipePipe 已经把整条链跑通了：登录 cookie 注入、mweb 客户端、WebView
  里跑 BotGuard 铸 PO token、SABR 分段下载。但它是个 Android App，
  逻辑散在 extractor 和客户端两层，没法直接给路由器上的其他服务用。
- 本项目把这条链搬成一个独立服务：Java 核心 + 无头 Chromium 顶替
  Android WebView，接口先定死，引擎在后面慢慢接、慢慢跟版，调用方
  不受影响。

## 当前状态（2026-12-19）

| 模块 | 状态 | 说明 |
|---|---|---|
| HTTP 接口层 | ✅ 完成并冒烟通过 | 鉴权、capabilities、登录会话、resolve、异步下载任务、预留 stream |
| 登录注入（接口侧） | ✅ | cookie 存取/状态/清除，值永不回显；登录后强制 mweb 已验证 |
| PO token 铸造（无头 Chromium） | ✅ **常驻 minter 已接** | 子进程保活 Chromium+minter，登录变更/临过期/失败自动重建 |
| PipePipe extractor 适配（resolve/mweb） | ✅ **已收进网关接口** | `POST /api/v1/resolve` 实测返回 26 条 SABR 格式；第二次 resolve 2.8s（minter 复用） |
| 本地 JS 解码（sig/n） | ✅ **已接并实测** | Node 常驻跑 EJS solver，冷解码约 2s、热解码毫秒级，不走远程回退 |
| SABR 下载驱动 | ✅ **已接并实测** | 音频 m4a + 480p mkv 均下载完成并 ffprobe 验证；post-live/断点续传未移植 |
| Docker 完整适配镜像 | ⏳ 已备、未实机构建 | Dockerfile/compose 就绪，布局模拟验证过；GitHub Actions 构建推 GHCR 后路由器 pull 实测（workflow 需网页端添加，见 docs/docker-workflow.yml） |
| session refresh（cookie 轮换） | ⏳ 未接 | 接口预留 |
| stream 代理播放 | 🔒 预留 | 接口占位，返回 501 |

### PO token 验证记录（2026-12-19，匿名）

用 `adapter-pipepipe/token-probe/token-probe.mjs` 在
chrome-headless-shell 159 上按 PipePipe 的路子完整跑通：

```
browser: HeadlessChrome/159.0.8154.112
home status: 200
bootstrap: {"clientName":"WEB","clientVersion":"2.20261217.00.00",
            "binding":"CONTENT","hasVisitorData":true,...}
botguardResponse bytes: 1868
GenerateIT status: 200
integrity token bytes: 72  ttlSeconds: 43200
minter ready
minted for dQw4w9WgXcQ  tokenBytes: 97  base64urlLen: 130
minted for aqz-KE-bpKQ  tokenBytes: 97  base64urlLen: 130
PROBE_OK
```

要点：UA 必须和浏览器引擎一致（只去掉 headless 标记，对应 PipePipe
去掉 WebView 的 `wv` 标记）；BotGuard 在 youtube.com 源的空白页里跑
（CDP 拦截文档请求回空白页，等价于 PipePipe 的
`loadDataWithBaseURL("https://www.youtube.com/", blank)`）；integrity
token 有效期 12 小时，minter 可复用按 videoId 逐个铸 token。

### 匿名 mweb resolve 验证记录（2026-12-19）

`adapter-pipepipe/resolve-probe/` 把整条链串起来实测：铸 token →
PipePipeExtractor（源码 javac 编译，JDK 25）以 mweb 客户端 +
token 回调 resolve `dQw4w9WgXcQ`，拿到标题/时长/播放量和
**22 条视频格式（2160p–144p）+ 4 条音频格式，全部
`delivery=SABR`**。sig/n 解码当时暂走 extractor 内置的远程回退
（api.pipepipe.dev），后已接本地解码器，见下方验证记录。

### 网关常驻 resolve 验证记录（2026-12-19）

`run-adapter.sh` 启动后 `capabilities` 返回 `engineWired:true,
poTokenProviderWired:true`（下载/本地解码仍 false）。
`POST /api/v1/resolve {videoId:dQw4w9WgXcQ, client:mweb}` 首次
8.2s（含 minter 冷启动）返回 26 条格式（itag 313 2160p vp9 …
249 opus，全部 SABR，带宽高/fps/码率）；换视频第二次 2.8s，
bootstrap 只跑了一次。默认 client（visionos）同样可 resolve
（19 条格式）。

### SABR 下载验证记录（2026-12-19）

`capabilities` 返回 `sabrDownloadWired:true` 后实测两个任务：
音频（quality=audio, m4a）完成 3,449,447 字节，ffprobe 为 AAC
213.09s；480p mkv（h264 854×480 + opus）约 20s 完成
17,537,274 字节，时长 213.06s，`/downloads/{id}/file` 取回文件
sha256 与落盘一致。驱动移植自 PipePipeClient 的 SabrDownloader /
SabrSegmentWriter / SabrRequestCoordinator / attestation 重试
（普通 VOD 路径）；post-live 与断点续传 checkpoint 未移植，
post-live 任务返回 `POST_LIVE_NOT_SUPPORTED`。合并用系统
ffmpeg stream copy（`SABR_FFMPEG_BIN` 可指定路径）。

### 本地 JS 解码验证记录（2026-12-19）

`capabilities` 四项 wired 全为 true。本地解码器移植自
PipePipeClient 的 WebViewJavaScriptDecoder：embed 页找 playerId、
base.js 24h 落盘缓存、signatureTimestamp 提取；EJS solver
（assets/ejs 原样 vendoring）在常驻 Node 子进程运行，不需要浏览器。
实测 player d61253e6（signatureTimestamp 20805，base.js 约 3.2MB），
冷解码 1969ms、热解码 8ms/1ms，resolve 26/32 条格式、音频下载
完整跑通，全程未走 api.pipepipe.dev 远程回退（extractor 只在本地
解码抛错时才回退，日志无此记录）。

## 架构

```
其他应用 (QinTube / MyWrtHub / 脚本)
        │  HTTP JSON, /api/v1, X-Api-Key 鉴权
        ▼
┌────────────────────────────────────────────────────┐
│ sabr-gateway 核心 (Java, 无第三方依赖)               │
│  api/HttpApiServer   公开接口                        │
│  core                配置 / 登录会话 / 任务编排       │
│  model               线上模型（稳定契约）             │
│  spi                 内部接口（见下）                 │
├────────────────────────────────────────────────────┤
│ 适配层 adapter-pipepipe (进行中)                     │
│  ExtractorEngine      ← PipePipeExtractor (mweb)    │
│  LoginSessionProvider ← cookie 注入 + SAPISIDHASH    │
│  PoTokenProvider      ← 无头 Chromium 跑 BotGuard ✅ │
│  JsDecoder            ← 无头 Chromium 解 sig/n       │
│  SabrDownloadDriver   ← YoutubeSabrSession + 合并    │
└────────────────────────────────────────────────────┘
        │
        ▼
   YouTube (InnerTube mweb + SABR)
```

为什么不能只搬 extractor：PO token 生成和 sig/n JS 解码在 PipePipe
客户端层，extractor 只留了回调口
（`NewPipe.setYoutubePoTokenResolver`、`YoutubeApiDecoder.setLocalDecoder`）。
所以适配层 = extractor 芯 + 客户端三件套的等价实现，其中 WebView
换成无头 Chromium。详细映射见
[docs/PIPEPIPE-INTEGRATION.md](docs/PIPEPIPE-INTEGRATION.md)。

## 两种部署路线（都要）

详细实施步骤（Dockerfile/compose/部署验证、App 移植结构与验收）
见 [docs/DEPLOYMENT-AND-APP.md](docs/DEPLOYMENT-AND-APP.md)。

同一套引擎，两种落点，接口契约不变：

### 路线 A：网关 Docker（路由器常驻）

网关打包成 Docker 镜像跑在路由器上，QinTube / MyWrtHub / 脚本在
局域网调 `/api/v1`。cookie 只存路由器本地，下载文件落路由器硬盘。

- 镜像内容：JDK 25 + Node + 无头 Chromium（铸 token）+ ffmpeg +
  extractor/适配层；数据卷存 cookie 与下载目录，API key 与 token
  两个 key 走环境变量。
- 内存实测（2026-12-19，resolve 跑起来后）：Java 142MB、Node
  解码器 298MB、Node minter 57MB、Chromium 子进程合计约 168MB，
  总 RSS 约 663MB（含共享页重复计数）；刚启动未干活时约 66MB
  （minter/解码器懒启动）。比 PipePipe 手机 App（共享系统 WebView，
  播放时约 150–300MB）大 2–3 倍，主要是独立 Chromium + Node +
  JVM。优化项：JVM 限堆、Chromium 单进程参数、minter 空闲退出。
- 状态：⏳ Dockerfile/compose 已备（完整适配镜像），未实机构建验证。

### 路线 B：引擎进 App（Android 单机）

把适配层移植进 QinTube App，单机闭环，不依赖路由器：

| 网关组件 | App 等价实现 |
|---|---|
| 无头 Chromium 铸 token | Android WebView 跑 BotGuard（PipePipe 原生路子） |
| Node EJS 解码器 | WebView 跑 EJS solver 或嵌 QuickJS |
| Java extractor + 下载驱动 | 直接编进 App（同为 Java，驱动基本平移） |
| ffmpeg 合并 | MediaMuxer 或 ffmpeg-kit |
| cookie 手动注入 | App 内 WebView 登录后抓 cookie 存本地 |

- 内存回到手机 App 量级（共享系统 WebView）。
- 代价：适配层二次移植 + WebView 生命周期/后台下载/前台服务；
  每台手机各跑一份，文件在手机上，更新发新版 App。
- 状态：⏳ 待 QinTube 源码接入。

两条路线共用同一套 SPI 切分与验证过的协议逻辑；登录态验证在
路线 A 里由用户在局域网/App 内本地注入 cookie 完成，cookie 不经过
聊天与外网。

## 接口一览

详细接口文档（字段/错误码/接入流程/Android 要点）见
[docs/API.md](docs/API.md)，机器可读契约见 [openapi.yaml](openapi.yaml)。设置 `SABR_API_KEY` 后，
`/api/v1/*` 需要 `Authorization: Bearer <key>` 或 `X-Api-Key: <key>`；
`/healthz` 不需要。错误统一为
`{"error":{"code":"...","message":"..."}}`，code 是稳定的机器可读值。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/healthz` | 健康检查（免鉴权） |
| GET | `/api/v1/capabilities` | 引擎/token/解码器是否接好、登录态、可用 client |
| GET | `/api/v1/session` | 登录状态（不回显 cookie 值） |
| PUT | `/api/v1/session/cookies` | 注入登录 cookie `{cookieHeader}` |
| DELETE | `/api/v1/session` | 清除登录 |
| POST | `/api/v1/session/refresh` | 轮换短期 session cookie（待接） |
| POST | `/api/v1/resolve` | `{videoId\|url, client?}` → 元数据 + 格式列表 |
| POST | `/api/v1/downloads` | 建下载任务 → `202 {id, state:QUEUED,...}` |
| GET | `/api/v1/downloads` / `/{id}` | 任务列表 / 单个任务（进度、错误码） |
| POST | `/api/v1/downloads/{id}/cancel` | 取消任务 |
| DELETE | `/api/v1/downloads/{id}` | 删除任务记录 |
| GET | `/api/v1/downloads/{id}/file` | 下载完成的文件（未完成 409） |
| GET | `/api/v1/stream/{videoId}` | **预留**代理播放流，未实现返回 501 |

下载请求字段：`videoId|url` 必填其一；`videoItag/audioItag` 精确选
格式，或 `quality`（`best|2160p|1440p|1080p|720p|480p|audio`）；
`container`（`mkv|mp4|webm|m4a|opus`）；`outputName`；`client`
（`mweb|visionos|tv_samsung`，登录时忽略、强制 mweb，与 PipePipe 一致）。

任务状态机：`QUEUED → RESOLVING → DOWNLOADING → MUXING → COMPLETED`，
失败 `FAILED`（带 `errorCode`），取消 `CANCELLED`。post-live 等无总长
场景 `progress` 为 null。

调用示例（纯标准库）：[examples/client.py](examples/client.py)

```bash
curl -H 'X-Api-Key: <key>' localhost:18765/api/v1/capabilities
curl -X PUT -H 'X-Api-Key: <key>' \
  -d '{"cookieHeader":"LOGIN_INFO=...; SAPISID=...; __Secure-3PAPISID=..."}' \
  localhost:18765/api/v1/session/cookies
curl -X POST -H 'X-Api-Key: <key>' \
  -d '{"url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}' \
  localhost:18765/api/v1/resolve
curl -X POST -H 'X-Api-Key: <key>' \
  -d '{"videoId":"dQw4w9WgXcQ","quality":"1080p","container":"mkv"}' \
  localhost:18765/api/v1/downloads
```

## 运行

带 PipePipe 适配运行（resolve 可用；需 JDK 25、Node 22+、
chrome-headless-shell/Chromium、PipePipe 检出）：

```bash
PIPEPIPE_EXTRACTOR_DIR=/path/to/PipePipe/PipePipeExtractor \
JAVA_HOME=/path/to/jdk25 adapter-pipepipe/build-adapter.sh
JAVA_HOME=/path/to/jdk25 CHROME_BIN=/path/to/chrome-headless-shell \
SABR_GOOGLE_API_KEY=... SABR_REQUEST_KEY=... SABR_API_KEY=改成你的key \
./run-adapter.sh
curl -X POST -H 'X-Api-Key: 改成你的key' \
  -d '{"videoId":"dQw4w9WgXcQ","client":"mweb"}' \
  localhost:18765/api/v1/resolve
```

只跑接口层（JDK 17+，核心无第三方依赖，resolve 返回 501）：

```bash
./build.sh
SABR_API_KEY=改成你的key ./run.sh
```

Docker（完整适配镜像：JDK 25 + Node 22 + chrome-headless-shell 159 +
ffmpeg，构建时按固定 commit 拉 PipePipeExtractor 并编译适配层，
`capabilities` 四项 wired 全 true；不再是早期只跑接口层的 501 镜像）：

```bash
SABR_API_KEY=改成你的key docker compose up -d --build
curl -H 'X-Api-Key: 改成你的key' localhost:18765/api/v1/capabilities
```

注意：

- compose 默认只绑 `127.0.0.1:18765`。在路由器上部署后，注入 cookie
  可在路由器 SSH 里 curl 本机，或设 `SABR_BIND=路由器LAN IP` 从局域网
  访问（务必先设强 `SABR_API_KEY`，cookie 注入接口也在鉴权后）。
- 镜像构建时会把 PipePipeClient 的 `LocalDomPoTokenProvider.kt`
  （固定 commit）放进镜像，minter 从中读两个 token key，和本地
  `PIPEPIPE_PROVIDER_KT` 同理；key 本身是上游源码里公开的，但镜像
  不要推到公开 registry。想自备 key 可设 `SABR_GOOGLE_API_KEY` /
  `SABR_REQUEST_KEY` 覆盖。
- 登录 cookie、下载文件在 `./data` 卷里，删容器不丢。
- 镜像布局已在本机模拟验证（403 个源文件编译、healthz、
  capabilities 四项 true）；镜像本身的 `docker build` 尚未在真实
  Docker 环境跑过，首次部署以路由器上构建结果为准。

环境变量：

| 变量 | 默认 | 说明 |
|---|---|---|
| `SABR_HOST` | `127.0.0.1` | 监听地址 |
| `SABR_PORT` | `18765` | 监听端口（避开 QinTube 的 8765） |
| `SABR_API_KEY` | 空 | 设置后 `/api/v1/*` 需要鉴权 |
| `SABR_DATA_DIR` | `data` | 数据目录，cookie 存 `session.cookies`（0600） |
| `SABR_DOWNLOAD_DIR` | `data/downloads` | 下载文件目录 |

PO token 探针（Node 22+ + chrome-headless-shell/Chromium）：

```bash
cd adapter-pipepipe/token-probe
CHROME_BIN=/path/to/chrome-headless-shell \
SABR_GOOGLE_API_KEY=... SABR_REQUEST_KEY=... \
node token-probe.mjs
# 成功最后一行 PROBE_OK；设 SABR_COOKIE_HEADER 则用登录 cookie 跑
```

两个 key 不在本仓库存放：从 PipePipe 源码
`LocalDomPoTokenProvider.kt` 里取，或用 `PIPEPIPE_PROVIDER_KT`
指向该文件让探针自己读。

## 目录结构

```
.
├── README.md                  本文件
├── LICENSE                    GPL-3.0
├── openapi.yaml               接口契约（调用方以此为准）
├── build.sh / run.sh          本地构建运行
├── Dockerfile / docker-compose.yml
├── src/main/java/com/qjt0409/sabrgateway/
│   ├── Main.java              入口 + 适配层装配点
│   ├── api/HttpApiServer.java 公开 HTTP 接口
│   ├── core/Core.java         配置/会话/任务存储/编排/未接引擎占位
│   ├── model/Models.java      线上模型
│   └── spi/Spi.java           内部 SPI 定义
├── adapter-pipepipe/
│   ├── token-probe/           无头 Chromium 铸 PO token 验证 ✅
│   │   ├── token-probe.mjs
│   │   ├── sabr_po_token.js   vendored 自 PipePipe (GPL-3)
│   │   └── README.md
│   ├── resolve-probe/         extractor + mweb resolve 验证 ✅
│   ├── minter/minter.mjs      常驻 PO token minter 子进程 ✅
│   ├── src/.../adapter/       网关适配层（引擎/minter 客户端/入口）
│   └── build-adapter.sh       适配层构建（javac，无 Gradle）
├── docs/PIPEPIPE-INTEGRATION.md  PipePipe 组件 → SPI 映射与接入步骤
└── examples/client.py         调用示例
```

## 路线图

1. ✅ 接口层 + 登录会话 + 任务生命周期
2. ✅ 无头 Chromium 铸 PO token 验证（匿名）
3. ✅ 常驻 Chromium minter 收进 `PoTokenProvider`；✅ 本地 JS 解码（Node + EJS）
4. ✅ PipePipeExtractor resolve 收进网关接口；⏳ 登录态实测（需真实 cookie）
5. ✅ SABR 下载驱动（VOD）：分段拉取、attestation/reload 自愈、ffmpeg 合并；
   ⏳ 断点续传 + post-live
6. ⏳ session refresh：cookie 轮换保活
7. 🔒 stream 代理播放接口实现
8. ⏳ 路线 A：完整 Docker 镜像部署路由器，QinTube 改走本服务接口
9. ⏳ 路线 B：引擎移植进 QinTube App（WebView 铸 token/解码）

## 安全注意

- cookie 等于登录凭据：只存本地文件（0600），接口永不回显；不要把
  cookie 发到聊天/工单/日志里，注入只走局域网接口或 App 本地。
  服务默认
  只绑 127.0.0.1，对外暴露务必设 `SABR_API_KEY` 并走反代 TLS。
- PO token 不对外暴露，只在服务内部流转。
- 登录 cookie 建议用小号；YouTube 账号风控自担。

## 上游与许可

- 上游：[InfinityLoop1308/PipePipe](https://github.com/InfinityLoop1308/PipePipe)
  （含 PipePipeClient / PipePipeExtractor），基线主线 `8f8ec7aa`
  （2026-12-18）。`sabr_po_token.js` vendored 自 PipePipeClient，
  文件头有出处标注。
- 本项目 GPL-3.0，与上游一致，见 [LICENSE](LICENSE)。
- 与 YouTube / Google 无关；下载内容请遵守当地法律与平台条款，
  仅用于个人学习与自有内容管理。

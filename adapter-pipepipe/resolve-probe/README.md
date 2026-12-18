# resolve 探针：extractor + mweb + PO token

验证整条匿名链：无头 Chromium 铸 PO token → PipePipeExtractor 以
mweb 客户端 resolve 视频 → 拿到 SABR 格式列表。

## 已验证（2026-12-19，匿名）

```
RESOLVE_OK
name: Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)
durationSeconds: 213
videoOnlyStreams: 22   (itag 313 2160p WebM … 394 144p, 全部 delivery=SABR)
audioStreams: 4        (251/140/250/249, 全部 SABR)
```

注意：sig/n 解码这一步走了 extractor 内置的远程回退
（`api.pipepipe.dev`，日志 `ejs.playerMetadata.remoteFallback`）。
上游注释明确说第三方应自建解码服务；正式适配层要把本地解码器
（无头 Chromium 跑 player JS，或自建 PipePipeEJS）接上
`YoutubeApiDecoder.setLocalDecoder`，不能长期依赖公共实例。

## 跑法

前置：PipePipe 仓库检出（含子模块）、JDK 25、Node 22+、
chrome-headless-shell/Chromium。

```bash
PIPEPIPE_EXTRACTOR_DIR=/path/to/PipePipe/PipePipeExtractor \
JAVA_HOME=/path/to/jdk25 \
CHROME_BIN=/path/to/chrome-headless-shell \
SABR_GOOGLE_API_KEY=... SABR_REQUEST_KEY=... \
./build-and-run.sh
# VIDEO_ID=xxxx 换视频；SABR_DOWNLOADER=curl 适用于 JVM TCP 被
# 出口代理拦、但 curl 能通的沙箱环境（正式部署用默认 OkHttp）
```

脚本做的事：curl 拉依赖 jar（版本与 extractor 的 build.gradle 对齐）
→ Wire 生成 proto 代码 → javac 编 extractor + timeago-parser + 探针
（不用 Gradle）→ `mint-token.mjs` 铸 token 写临时 JSON（0600，
用完删除）→ Java 探针以 mweb + token 回调 resolve 并打印格式表。

## 文件

- `ResolveProbe.java` — OkHttp Downloader（读 `https_proxy`）、
  curl Downloader（沙箱用）、mweb 设置、token 回调、格式打印
- `mint-token.mjs` — token 探针的供 token 版，输出
  `{visitorData, clientVersion, playerPoToken, userSessionId, binding}`
- `build-and-run.sh` — 一键构建运行
- `libs/`、`build/` — 构建产物，不进仓库

正式适配层会把这条链收进常驻进程：Chromium 常驻铸 token +
本地 JS 解码，extractor 常驻 resolve，通过网关 SPI 供 `/api/v1`
调用，不再每次冷启动。

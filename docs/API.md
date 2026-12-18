# sabr-gateway 接口文档（/api/v1）

给调用方（QinTube / MyWrtHub / 脚本）看的完整接口说明。机器可读契约
见 [../openapi.yaml](../openapi.yaml)，本文是它的详细展开：每个接口的
请求字段、响应字段、状态码、错误码和接入流程。

## 基本约定

- 基地址：网关部署在哪就调哪，默认 `http://127.0.0.1:18765`；
  部署在路由器上时局域网调 `http://10.0.1.1:18765`（以实际为准）。
- 鉴权：设置了 `SABR_API_KEY` 后，`/api/v1/*` 必须带
  `X-Api-Key: <key>` 或 `Authorization: Bearer <key>` 之一；
  没带或错了返回 `401 UNAUTHORIZED`。`/healthz` 免鉴权。
- 请求/响应都是 JSON（文件下载接口除外），UTF-8。
- 错误统一格式，HTTP 状态码与 `code` 一起看：

```json
{"error": {"code": "RESOLVE_FAILED", "message": "extractor resolve failed: ..."}}
```

`code` 是稳定的机器可读值，调用方按 code 分支处理，不要解析 message。

## 接入流程（典型）

```
1. GET  /healthz                      服务活着吗
2. GET  /api/v1/capabilities          引擎/token/下载/解码接好没、登录没
3. PUT  /api/v1/session/cookies       (可选) 注入登录 cookie，之后强制 mweb
4. POST /api/v1/resolve               链接 → 标题 + 格式列表，给用户选清晰度
5. POST /api/v1/downloads             建下载任务，拿到 job id
6. GET  /api/v1/downloads/{id}        轮询进度（建议 1–2 秒一次）
7. GET  /api/v1/downloads/{id}/file   COMPLETED 后取文件
```

## 接口详情

### GET /healthz

免鉴权。响应 `200 {"status":"ok"}`。

### GET /api/v1/capabilities

```json
{
  "apiVersion": "v1",
  "engineWired": true,
  "sabrDownloadWired": true,
  "poTokenProviderWired": true,
  "jsDecoderWired": true,
  "loggedIn": false,
  "clients": ["visionos", "tv_samsung", "mweb"],
  "features": {"resolve": true, "downloads": true, "session": true, "stream": false}
}
```

四个 `*Wired` 全 true 才是完整引擎；`stream:false` 表示代理播放
接口未实现。调用方应在启动时查一次并据此灰掉不可用功能。

### 登录会话

#### GET /api/v1/session

```json
{"configured": true, "loggedIn": true, "hasLoginInfo": true,
 "hasSapisid": true, "updatedAt": "2026-12-19T01:00:00Z"}
```

只报状态，**永不回显 cookie 值**。`loggedIn` 的判定：cookie 里同时
有 `LOGIN_INFO` 和 SAPISID 家族。

#### PUT /api/v1/session/cookies

```json
{"cookieHeader": "LOGIN_INFO=...; SAPISID=...; __Secure-1PAPISID=...; __Secure-3PAPISID=...; SID=...; ..."}
```

- 传 youtube.com 的完整 Cookie 请求头字符串（`name=value; name=value`）。
  从浏览器导出的 Netscape `cookies.txt` 需要调用方先转成这个格式。
- 至少包含 `LOGIN_INFO` + SAPISID 家族，否则 `400 INVALID_COOKIES`。
- cookie 落盘 `SABR_DATA_DIR/session.cookies`，权限 0600。
- 注入后：所有 resolve/下载**强制 mweb**（忽略请求里的 client，
  与 PipePipe 一致）；PO token minter 失效重建，改走 session 绑定。
- 响应同 GET session。
- 安全：cookie 等于登录凭据，只在局域网/App 本地注入，不要发到
  聊天、日志或工单里。

#### DELETE /api/v1/session

清除登录，回到匿名。响应同 GET session（`loggedIn:false`）。

#### POST /api/v1/session/refresh

轮换短期 session cookie 保活。**未实现**，返回
`501 SESSION_REFRESH_NOT_WIRED`。cookie 过期时重新 PUT 即可。

### POST /api/v1/resolve

请求：

```json
{"url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "client": "mweb"}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `videoId` | 与 url 二选一 | 11 位视频 ID |
| `url` | 与 videoId 二选一 | watch / youtu.be / shorts 等链接，服务端提取 ID |
| `client` | 否 | `mweb` / `visionos` / `tv_samsung`；匿名默认 `visionos`，登录强制 `mweb` |

响应（节选，实测）：

```json
{
  "videoId": "dQw4w9WgXcQ",
  "title": "Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)",
  "author": "Rick Astley",
  "durationSeconds": 213,
  "live": false,
  "postLive": false,
  "client": "mweb",
  "loggedIn": false,
  "formats": [
    {"itag": 313, "kind": "video", "container": "webm", "codec": "vp9",
     "width": 3840, "height": 2160, "fps": 25, "bitrate": 18076636,
     "audioLanguage": null, "sabr": true},
    {"itag": 249, "kind": "audio", "container": "webm", "codec": "opus",
     "width": null, "height": null, "fps": null, "bitrate": 49496,
     "audioLanguage": null, "sabr": true}
  ],
  "extra": {"viewCount": 1847818949, "streamType": "VIDEO_STREAM"}
}
```

- `kind`：`video`（纯视频）/ `audio` / `muxed`（音视频合一，SABR
  场景通常没有）。
- `sabr:true` 表示该格式没有直链、只能走 SABR 下载（本网关的
  downloads 接口），调用方不要试图自己拼 URL 下载。
- 耗时参考：首次含 minter 冷启动约 8–10 秒，之后约 3 秒。
  调用方要给足超时（建议 60 秒）并显示加载状态。
- 错误：`400 INVALID_VIDEO`（链接/ID 解析不出）、
  `502 RESOLVE_FAILED`（提取失败，看 message）、
  `501 ENGINE_NOT_WIRED`（引擎未接的部署）。

### 下载任务

#### POST /api/v1/downloads

```json
{
  "videoId": "dQw4w9WgXcQ",
  "quality": "1080p",
  "container": "mkv",
  "outputName": "可选，自定义文件名（不带扩展名）",
  "client": "mweb"
}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `videoId` / `url` | 二选一 | 同 resolve |
| `quality` | 否 | `best`（默认）/ `2160p` / `1440p` / `1080p` / `720p` / `480p` / `audio`（只要音频） |
| `container` | 否 | `mkv`（默认）/ `mp4` / `webm` / `m4a` / `opus`；选 mp4/m4a 时优先 mp4 视频 + m4a 音频 |
| `videoItag` / `audioItag` | 否 | 精确选格式（来自 resolve 的 itag），给了就覆盖 quality 的对应轨 |
| `outputName` | 否 | 输出文件名（不带扩展名）；不给则用视频标题，重名自动加 `(2)` |
| `client` | 否 | 同 resolve；登录强制 mweb |

响应 `202`，任务对象：

```json
{
  "id": "a8ac40ff-66e7-4072-9eb9-20dd7df5e42b",
  "state": "QUEUED",
  "videoId": "dQw4w9WgXcQ",
  "client": "mweb",
  "quality": "480p",
  "container": "mkv",
  "videoItag": null, "audioItag": null,
  "title": null,
  "bytesDownloaded": 0, "bytesTotal": null, "progress": null,
  "outputFile": null, "errorCode": null, "errorMessage": null,
  "createdAt": "2026-12-19T01:28:00Z", "updatedAt": "2026-12-19T01:28:00Z"
}
```

#### GET /api/v1/downloads 与 GET /api/v1/downloads/{id}

列表返回 `{"jobs": [...]}`；单个返回任务对象。轮询看：

- `state`：`QUEUED → RESOLVING → DOWNLOADING → MUXING → COMPLETED`；
  失败 `FAILED`，取消 `CANCELLED`。
- `bytesDownloaded / bytesTotal / progress`（0–1）：总长未知时
  `bytesTotal`、`progress` 为 null，调用方显示不确定进度。
- `title` 在解析完成后填入；`outputFile` 完成后是文件名。
- `FAILED` 时看 `errorCode` / `errorMessage`（见错误码表）。
- id 不存在：`404 JOB_NOT_FOUND`。

#### POST /api/v1/downloads/{id}/cancel

取消任务，响应更新后的任务对象。已完成的任务取消无效。

#### DELETE /api/v1/downloads/{id}

取消（若在跑）并删除任务记录，响应 `{"deleted": true}`。不删已下载的文件。

#### GET /api/v1/downloads/{id}/file

`COMPLETED` 后取文件，`Content-Disposition` 带文件名。
未完成返回 `409 FILE_NOT_READY`，文件被删返回 `404 FILE_NOT_FOUND`。
大文件注意流式读取，不要整包进内存。

### GET /api/v1/stream/{videoId}

**预留**代理播放流，未实现，返回 `501 STREAM_NOT_IMPLEMENTED`。

注意：任务记录只存在网关内存里，网关重启后任务列表清空（已下载
文件还在下载目录）。调用方不要把 job id 当长期凭证。

## 错误码表

| code | HTTP | 含义 / 调用方处理 |
|---|---|---|
| `UNAUTHORIZED` | 401 | API key 缺失或错误 |
| `NOT_FOUND` | 404 | 路径不存在 |
| `INVALID_VIDEO` | 400 | videoId/url 解析不出视频 ID |
| `INVALID_COOKIES` | 400 | cookie 缺 LOGIN_INFO 或 SAPISID 家族 |
| `JOB_NOT_FOUND` | 404 | 下载任务 id 不存在 |
| `FILE_NOT_READY` | 409 | 任务未完成就来取文件 |
| `FILE_NOT_FOUND` | 404 | 任务完成但文件已不在 |
| `ENGINE_NOT_WIRED` | 501 | 该部署没接引擎（只有接口层） |
| `SESSION_REFRESH_NOT_WIRED` | 501 | cookie 轮换未实现，重新 PUT |
| `STREAM_NOT_IMPLEMENTED` | 501 | 代理播放未实现 |
| `RESOLVE_FAILED` | 502 | 提取失败（视频不可用/风控/网络），可重试 |
| `TOKEN_MINT_FAILED` / `TOKEN_PROVIDER_FAILED` | 502 | PO token 铸造失败，可重试；持续失败查网关日志 |
| `FORMAT_NOT_FOUND` | 任务 FAILED | 指定 itag/清晰度不存在，重新 resolve 选格式 |
| `SABR_NOT_AVAILABLE` | 任务 FAILED | 该视频无 SABR 信息 |
| `SABR_NO_TOKEN` | 任务 FAILED | SABR 信息缺 PO token |
| `POST_LIVE_NOT_SUPPORTED` | 任务 FAILED | post-live 下载未移植 |
| `DOWNLOAD_STALLED` | 任务 FAILED | 长时间无进展，可重试 |
| `DOWNLOAD_FAILED` | 任务 FAILED | 下载失败，看 errorMessage |
| `MUX_FAILED` | 任务 FAILED | ffmpeg 合并失败 |
| `CANCELLED` | 任务 CANCELLED | 用户取消 |
| `INTERNAL` | 500 | 网关内部错误 |

## 调用示例

curl 全流程：

```bash
KEY=你的key; B=http://10.0.1.1:18765
curl -s $B/healthz
curl -s -H "X-Api-Key: $KEY" $B/api/v1/capabilities
# (可选) 注入登录 cookie，只在局域网做
curl -s -X PUT -H "X-Api-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"cookieHeader":"LOGIN_INFO=...; SAPISID=...; ..."}' \
  $B/api/v1/session/cookies
curl -s -X POST -H "X-Api-Key: $KEY" \
  -d '{"url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}' \
  $B/api/v1/resolve
JOB=$(curl -s -X POST -H "X-Api-Key: $KEY" \
  -d '{"videoId":"dQw4w9WgXcQ","quality":"1080p","container":"mkv"}' \
  $B/api/v1/downloads)
# 取 JOB 里的 id 轮询，COMPLETED 后：
curl -s -H "X-Api-Key: $KEY" -o out.mkv $B/api/v1/downloads/<id>/file
```

Python（纯标准库）示例见 [../examples/client.py](../examples/client.py)。

Android（QinTube）接入要点：

- 用 OkHttp/HttpURLConnection 即可，JSON 用 org.json；所有请求放
  后台线程，resolve 超时给 60 秒。
- 网关地址与 API key 做成设置项存 SharedPreferences；默认地址
  填路由器 IP:18765。
- cookie 注入走 App 内 WebView 登录后抓取，再 PUT 到网关；
  不要把 cookie 打进日志。
- 下载进度轮询 1–2 秒；App 切后台时任务在网关继续跑，回来
  重新拉任务列表即可，不需要前台服务保活下载本身。
- 路线 B（引擎进 App）不走 HTTP，接口契约对应 App 内部的
  resolve/download/session 三个门面，字段与本文一致，方便两条
  路线共用 UI 层。

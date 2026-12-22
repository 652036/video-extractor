# video-extractor

粘贴公开分享口令或链接，提取视频、音频，或预览并逐张保存图片。提供**独立安卓 App** 和**电脑端 Web / API 服务**两种用法。

<p align="center">
  <a href="README.md">简体中文</a> ·
  <a href="docs/en/README.md">EN</a> ·
  <a href="docs/ja/README.md">ja</a> ·
  <a href="docs/ko/README.md">ko</a> ·
  <a href="docs/es/README.md">es</a> ·
  <a href="docs/fr/README.md">fr</a> ·
  <a href="docs/de/README.md">de</a> ·
  <a href="docs/pt-BR/README.md">pt-BR</a> ·
  <a href="docs/ru/README.md">ru</a> ·
  <a href="docs/ar/README.md">ar</a>
</p>

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Python](https://img.shields.io/badge/Python-3.10%2B-blue.svg)](https://www.python.org/)
[![FastAPI](https://img.shields.io/badge/FastAPI-0.141-009688.svg)](https://fastapi.tiangolo.com/)

**仅支持公开且你有权保存的视频、音频和图片。** 腾讯视频、爱奇艺、优酷、芒果TV、Netflix、Disney+、HBO、Prime Video、Spotify、Hulu 等会员 / DRM 平台以及微信视频号会在解析前直接拦截，不做会员破解、Cookie 窃取或抓包绕过。

## 安卓端（手机本地直接跑）

独立的 Kotlin / Jetpack Compose 客户端位于 [android/](android/)，直接在手机本地解析和下载，不需要自己搭服务端。APK 直接在 [Releases](https://github.com/652036/video-extractor/releases) 下载，构建方法见 [android/README.md](android/README.md)。

- 图片模式支持公开 HTTPS 图片直链、静态正文图片与页面分享图，逐张预览并保存到相册 `Pictures/VideoExtractor`
- 视频支持抖音、快手、闲鱼、小红书、B 站、YouTube、TikTok、X (Twitter)、Instagram、Facebook、Reddit、Vimeo 及常见网页视频
- 支持从其他 App 直接「分享」到本应用，自动识别口令里的链接
- 支持多线程分段下载、前台服务后台 / 锁屏下载、按需在线预览、直接保存到相册 `Movies/VideoExtractor`
- 碰到登录或风控限制时，可切到内置浏览器打开，Cookie 仅存在本机，随时一键清除

## 电脑端 Web / API

视频模式并行调用多个解析引擎（`share-page`、`douyin-browser`、`xianyu`、`yt-dlp`、`videofetch`、`you-get`、`webparser`、`lux`），谁先拿到结果就用谁，其余自动取消。

### 提取音频

粘贴公开且有权保存的媒体链接，选择输出格式，点击 **提取音频**。有预览时可以先试听，再下载。直接保存原音频无需转码，导出 MP3 需要在服务端安装 FFmpeg。

### 提取图片

粘贴图片直链或公开图文链接，点 **提取图片**。用「上一张 / 下一张」浏览，点「下载图片」保存当前预览的文件，不转码，也不从视频截帧。原有「解析视频」和 Ctrl / ⌘ + Enter 仍走视频流程。

- 支持 JPEG、PNG、WebP、GIF，单张最多 16 MiB。按首次出现顺序去重，最多 30 张。翻到某张时才读取并检查该文件。
- 优先读取页面中与作品 ID 对应的公开图集（部分抖音、小红书页面内嵌的标准 JSON），其次查找 `<article>` 正文图片。两者都没有时才展示 Open Graph 或 Twitter 分享图，**可能只有封面，不保证原始分辨率**。
- 图片模式不读取本机 Cookie，也不执行网页脚本。动态加载、要求登录或限制外链的页面可能无法提取。可以改用你有权访问的公开图片直链。

### 快速启动

**macOS / Linux**

```bash
cd video-extractor
chmod +x start.sh
./start.sh
```

**Windows**

```powershell
cd video-extractor
.\start.ps1
# 或直接运行 start.bat
```

启动后浏览器打开 **http://127.0.0.1:8787**。

启动脚本默认仅监听本机回环地址；确需其他设备访问时可显式传入 `--host` / `-BindAddress`，或设置 `VIDEO_EXTRACTOR_HOST`。

`start.sh` / `start.ps1` 会自动创建虚拟环境并尝试安装可选引擎（`videofetch`、`you-get`、Playwright）。`lux` 必须由管理员显式安装到 `bin/lux`（Windows 为 `bin/lux.exe`），并将 `VIDEO_EXTRACTOR_LUX_SHA256` 设置为可信二进制文件的 SHA-256；启动脚本只验证该文件，不会下载可执行文件。

**手动启动**

```bash
python3 -m venv .venv
# Windows: py -3 -m venv .venv && .venv\Scripts\activate
source .venv/bin/activate
pip install -r requirements.txt
# 可选：pip install videofetch you-get
python -m uvicorn app.main:app --host 0.0.0.0 --port 8787
```

电脑端使用 `yt-dlp` 合并音视频需要 `ffmpeg`：

```bash
# macOS
brew install ffmpeg

# Debian / Ubuntu
sudo apt-get install ffmpeg

# Windows
winget install --id Gyan.FFmpeg -e
# 或 choco install ffmpeg
```

## API

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/api/audio` | JSON `{"url":"...","format":"original"}`，按返回的预览和下载地址获取音频 |
| `POST` | `/api/images` | JSON `{"url":"..."}`，查找公开图片，不使用 Cookie |
| `GET` | `/api/images?job=...&index=1` | 按返回的 `download_url` 获取对应图片，序号从 1 开始 |
| `POST` | `/api/parse` | JSON `{"url":"..."}` 或 multipart 表单（`url`，可选 `cookies_file`、`cookies_from_browser`） |
| `GET` | `/api/download?job=...` | 下载解析结果文件 |
| `GET` | `/api/preview?job=...` | 在线预览视频流 |
| `GET` | `/api/health` | 查看引擎与 ffmpeg 状态（不返回 Cookie 内容） |
| `GET` | `/api/engines` | 查看已启用引擎列表 |
| `GET` | `/api/docs` | OpenAPI 接口文档 |

**图片示例**：将示例地址换成公开链接。成功时返回 `media_type: "image"`、`source`（`direct` / `gallery` / `article` / `metadata`）和有序的 `images`。每项包含 `index` 和本站相对路径 `download_url`，任务最多保留 15 分钟。候选不代表下载成功；过期后请重新提取。

```bash
curl -H 'Content-Type: application/json' -d '{"url":"https://example.org/post"}' http://127.0.0.1:8787/api/images
```

**视频**解析返回 `ok`、`title`、`ext`、`filesize`、`thumbnail`、`extractor`、`platform`、`download_url`、`direct_url`、`preview_url`、`job`，以及 `needs_merge`、`preview_available`、`media_verification` 和可选的 `media_warning`。`ok=true` 表示获得可处理的媒体或格式信息，不保证完整下载成功。

`media_verification` 区分 `header`（读到媒体头）、`manifest`（仅播放清单）、`requires_merge`（需下载合并）和 `preview_unavailable`（元数据可用但预览地址不可用）。`preview_available=false` 时不启动无效预览。明确的登录限制可能返回 `{ok:false, needs_cookie:true, hint:"..."}`；原始原因会保留，客户端 OAuth、TLS 或一般网络错误不会统一建议提供 Cookie。

超时设置：单引擎约 25 秒，普通链接整体约 30 秒；抖音 / 快手会优先并发 `share-page`、`webparser`、`lux`、`douyin-browser`，整体最长约 95 秒。

## 支持平台与已知限制

| 引擎 | 常见站点 | 说明 |
|---|---|---|
| **share-page** | 抖音、快手 | 直接解析游客分享页 HTML，无需 Cookie |
| **douyin-browser** | 抖音 | 无头 Chrome 打开分享页抓取视频地址 |
| **xianyu** | 闲鱼（`goofish.com` / `2.taobao.com` / `m.tb.cn`） | 展开短链后优先调 H5 免登录接口，有本地 Cookie 时升级 PC 高清接口，必要时回退无头浏览器 |
| **yt-dlp** | YouTube、B 站、TikTok、Instagram、X、Facebook、Reddit、微博、Vimeo 等 | 见 [yt-dlp 支持列表](https://github.com/yt-dlp/yt-dlp/blob/master/supportedsites.md) |
| **videofetch** | 抖音、快手、小红书、B 站等 | 仅启用公开 UGC 客户端 |
| **you-get** | 部分国内 / 社交网站 | 备用解析器 |
| **webparser** | 抖音、快手 | 公开免密钥接口 |
| **lux** | 抖音、快手 | 本地 `bin/lux` 备用 |

平台接口随时会变，偶发解析失败属正常现象：

- **抖音**：机房 IP 访问分享页经常拿不到 `play_addr`，家用网络或走手机端成功率高得多。
- **快手**：`yt-dlp` 不支持快手，`v.kuaishou.com` 短链较容易过期。
- **闲鱼**：无 Cookie 时在家庭宽带下可尝试免登录接口；机房 IP 容易撞阿里风控，要稳拿高清画质需配置本机 Cookie。
- **Vimeo / YouTube**：部分 IP 会要求登录验证，配置本机 Cookie 即可。

## 本地 Cookie（可选）

遇到需要登录的页面，可以通过 Netscape 格式的 `cookies.txt` 或 `--cookies-from-browser` 传入本机浏览器的登录态（仅用于当前任务）。

直接 HTTP 下载会保留 Cookie 文件中的域名、子域、路径和 Secure（仅 HTTPS）限制，并在每次重定向时重新匹配。此下载路径忽略 `extra_headers` 中无作用域信息的 `Cookie` 头；需要传入登录态时请提供 Netscape Cookie 文件。

**命令行启动**

```bash
# macOS / Linux
./start.sh --cookies /path/to/cookies.txt
./start.sh --cookies-from-browser chrome

# Windows PowerShell
.\start.ps1 -Cookies C:\path\to\cookies.txt
.\start.ps1 -CookiesFromBrowser chrome
```

**环境变量**

```bash
export VIDEO_EXTRACTOR_COOKIES=/path/to/cookies.txt
export VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER=chrome
./start.sh
```

**网页端**

仅未转发的本机回环请求可以指定服务器上的 Cookie 文件路径或浏览器。反向代理可能隐藏原始客户端地址，部署在代理后时请设置 `VIDEO_EXTRACTOR_DISABLE_LOCAL_COOKIE_OPTIONS=1`，禁用请求指定本机登录态。此开关不影响上传文件或服务端配置的默认 Cookie；共享实例请勿配置个人登录态。

展开页面里的「本机 Cookies」，上传 Netscape 格式的 `cookies.txt`（可用 [Get cookies.txt LOCALLY](https://chromewebstore.google.com/detail/get-cookiestxt-locally/cclelndahbckbenkjhflpdbgdldlbecc) 导出）或填写浏览器名称。不支持 JSON 格式。

## 其他文档

- 架构说明：[docs/zh-CN/architecture.md](docs/zh-CN/architecture.md)（[English](docs/architecture.md)）
- 多语言文档索引：[docs/README.md](docs/README.md)
- 更新记录：[CHANGELOG.md](CHANGELOG.md)
- 参与贡献：[CONTRIBUTING.md](CONTRIBUTING.md) · 安全反馈：[SECURITY.md](SECURITY.md)

## 许可证与声明

本项目基于 [Apache License 2.0](LICENSE) 开源（Copyright 2026 652036），第三方引擎遵循各自许可证，详见 [NOTICE](NOTICE)。

请仅下载你有权保存的公开内容，遵守各平台条款和当地法律。

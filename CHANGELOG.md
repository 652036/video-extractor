# 更新日志

本项目的所有重要变更都将记录在此文件中。

格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循[语义化版本](https://semver.org/lang/zh-CN/)规范。

## [1.5.0] - 2026-12-22

### Android

- 新增「提取音频」，可下载公开音频直链，或从支持的视频文件中提取音轨。手机端暂不支持从 HLS 和 DASH 分段流中分离音频。
- 改进下载取消、图片重试、小屏布局和 TalkBack 焦点，限制内置浏览器和解析器的网络请求。

### Web / API

- 新增「提取音频」和 `POST /api/audio`，支持预览和下载。导出 MP3 需要安装 FFmpeg。
- 保留浏览器捕获的 HLS 主播放列表，改进图片读取和网络连接复用。

## [1.4.0] - 2026-12-17

### Android

- 新增公开图片提取，支持 HTTPS 图片直链、静态正文图片和页面分享图，可逐张预览并保存至 `Pictures/VideoExtractor`。

### Web / API

- 新增「提取图片」和 `/api/images` 接口，支持 JPEG、PNG、WebP、GIF。按顺序浏览并下载当前图片，不重新编码。
- 可识别部分公开页面中与作品 ID 匹配的图集和正文图片。只有分享图时会提示可能是封面。图片模式不执行页面脚本，也不读取本机 Cookie。

## [1.3.2] - 2026-12-14

### Android

- 更新应用图标、首页和提取结果页。应用随系统切换浅色和深色，Android 12 及以上支持系统动态配色。
- 在线播放器内可调节 0.5×–2× 倍速和切换全屏。全屏按视频方向选择横屏或竖屏，切换时保留播放进度和倍速。
- 在右上角菜单新增「检查更新」，发现新版后可下载 GitHub Release 的 APK。

## [1.3.1] - 2026-12-13

### Android

- 1.3.1 修订版将 Clash 等 VPN 的 Fake-IP 兼容扩展到所有平台。解析、预览和下载共用当前 Android VPN 的路由，并继续拒绝本地及内网地址。
- 修复抖音分享短链直连展开失败时，内置浏览器已打开作品页却找不到视频的问题。
- 改善 Clash 等 VPN 在 Fake-IP 模式下的抖音解析、预览和保存兼容性。仅对受支持的抖音域名使用已连接的 VPN，继续拦截本地和内网地址。

## [1.3.0] - 2026-12-13

### Android

- 支持预览 DASH 视频，优化播放器首次加载，修复部分 Reddit 转发视频的音轨选择。DASH 暂支持预览和复制链接。
- 保存到相册前检查下载长度和 MP4 文件结构，减少残缺文件。取消下载或应用异常退出后，清理未完成的保存任务。
- 改进 TalkBack 控件标签、播放控制和下载状态播报。从其他应用分享链接时，先确认再解析。
- 按请求地址限制 Cookie 的使用，减少跨站跳转时的凭据泄露风险。受限网络请求改用直连，依赖系统 HTTP 代理的用户请留意。

### Web

- 改进多引擎回退、预览拖动和音轨选择。下载准备失败时，页面会显示错误提示。
- 改进键盘操作与焦点管理，减少本地文件读写对并发请求的影响。
- 加强访问来源和出站地址检查，对日志及错误提示中的敏感信息进行脱敏。

## [1.2.5] - 2026-12-07

### 修复

- **修复 Android 端 URL 提取正则截断问题**：移除 `UrlUtils.URL_RE` 作用在 `\u0080-\uFFFF` 排除集上的 `RegexOption.IGNORE_CASE`（Android ICU 正则会隐式启用 `UNICODE_CASE`，将 `U+017F (ſ)` / `U+212A (K)` 折叠为 ASCII `s`/`k`，导致快手、TikTok、小红书、Instagram、X、Reddit 等含 `s`/`k` 的链接在首个 `s`/`k` 处被截断），改为仅对协议头不区分大小写。
- **补齐 12 大平台多格式分享链接与口令兼容（Android）**：
  - 支持常见受支持平台裸域名（无 `https://` 前缀）与更多中文尾部标点剥离；对小红书、抖音、闲鱼、B站等 App 默认分享口令生成的已知第一方 `http://` 短链自动安全升级为 HTTPS（仍拒绝未知第三方明文 HTTP）。
  - **国内平台**：抖音新增 `z.douyin.com`、`.html` 路径兼容；快手新增 `kuaishouapp.com` / `v.kuaishouapp.com/s/`、`/profile/`、`/u/`、`/long-video/`，并在直连提取中多入口回退 `v.m.chenzhongtech.com`；小红书支持从 `/404/sec_...` 重定向的 `originalUrl` 恢复完整 `noteId` 与 `xsec_token`，并规范化 `/user/profile/` 与 `/notes/`、`/board/` 路径；闲鱼新增 `idlefish.com`、全系 `*.taobao.com` 闲鱼参数、`?item_id=` 与 `share.detail.<id>`；B站新增 `bili2233.cn`、`acg.tv`、大小写 `bv`/`BV`、`?bvid=` / `?aid=` 及 `player.bilibili.com?page=` 分 P 兼容。
  - **海外平台**：YouTube 新增 `/e/`、`/watch/<id>`、`youtu.be/shorts/` 与 `/attribution_link` 解包；TikTok 新增 `tiktokv.com`、`m.tiktok.com/v/<id>.html`、`/share/video/`、`/i18n/share/video/`、`/embed/v3/`、无用户名 `/@/video/<id>` 及标准页回退；X (Twitter) 新增 `fixupx.com`、`fixvx.com`；Instagram 新增 `/<username>/reel|p|tv/`、`/share/<token>`、`/share/p/<token>` 与 `instagr.am` 规范化；Facebook 新增 `fb.com`、`/reels/`、`/share/<token>` 及 `/plugins/video.php?href=` 解包；Reddit 新增 `/u/`、`/user/.../s/`、`v.redd.it`，修复 `#fragment` 拼接 `.json` 问题并支持 `old.reddit.com` 回退；Vimeo 新增 `/album/`、`/review/`、`/ondemand/` 及各路径 unlisted hash 解析。

### 验证

- 新增 `PlatformUrlFormatsTest` 离线单元测试，覆盖 Android ICU `UNICODE_CASE` 回归与 12 个平台 80+ 链接/口令变体；并在 Android 14 模拟器上完成 18 种多格式分享实测。

## [1.2.4] - 2026-12-06

### 修复

- **抖音分享页匿名 `ttwid` 预获取（Android & Web）**：在直连 `iesdouyin.com` / `m.douyin.com` 分享页前预获取匿名游客 `ttwid`（严格限定在抖音分享域名作用域，绝不发送任何用户 Cookie），让首轮请求即可稳定拿到 `videoInfoRes`；同时支持注册失败时依据分享页 `Set-Cookie: ttwid` 立即重试，以及旧缓存或过期 WebView Cookie 自动刷新回退。
- **抖音去水印 404 修复与多级回退**：修复 `m.douyin.com/aweme/v1/playwm/` 去水印后返回 HTTP 404 的问题，自动改写主机为 `aweme.snssdk.com/aweme/v1/play/`；补充 `play_addr.uri`、`bit_rate` 与 `JSONTokener` 解析回退；过滤 `douyin-browser` 候选中的 `.js`/`.css`/图片等静态资源；当 WebView 或无头浏览器首次加载抖音 `/share/` 页缺少 `videoInfoRes` 时自动重载一次。

### 验证

- 新增 Python（`pytest`）与 Android（`testDebugUnitTest`）离线回归测试，覆盖匿名 `ttwid` 注册、`Set-Cookie` 重试回退、`m.douyin.com` 去水印主机改写、`play_addr.uri` 回退及浏览器静态资源过滤。

## [1.2.3] - 2026-12-05

### 修复

- 同时保留 Android 与 Web / API 双端。支持展开常见的 Facebook / Instagram / TikTok 分享链接及其他第一方内容链接，保留签名参数，不把任意跳转链接直接送入不透明第三方引擎。
- 抖音、快手、TikTok、小红书、Instagram、Facebook 均按目标作品 ID 精确匹配结构化数据；保留 X（Twitter）多附件视频索引选择，不再把页面推荐流或广告误判为目标视频。Android 后台 WebView 兜底在这些推荐流平台也仅接受与目标帖子匹配的结构化数据。
- Web 端复用分享页解析已验证的展开结果来调度后续引擎；将普通 Vimeo 视频页规范化到同 ID 播放器入口并保留隐私哈希参数。
- 接受直链候选前限量探测媒体文件头，拒绝 HTTP 错误、伪装成视频的 HTML/JSON 响应以及异常分段范围。Web 端将合并流元数据、不可预览与可读播放清单与完整直链明确区分。
- 保留原始登录/鉴权错误提示，不再把所有失败都统一替换为 Cookie 提示；未安装浏览器可执行文件时正确将 `douyin-browser` 标记为不可用。
- Android 端保留 B 站分 P 选择，遇到无效分 P、多段 `durl` 或分离音视频轨道时明确拦截，不再静默保存第一集、第一段或静音视频；Reddit 缺少或无法确认音轨的视频以及 HLS/DASH 明确标记为仅预览/复制。
- 保存文件前再次校验实际媒体类型、响应字节数与相册发布结果；对重定向目标和每个播放资源重新计算 Android Cookie 作用域，拒绝 HTTPS 降级。

### 验证

- 新增路由选择、安全短链还原、目标作品身份校验、媒体响应检查、Cookie 作用域与下载完整性的离线回归测试。注：离线测试不代表所有平台当前线上可用性、整片解码或无水印状态。

## [1.2.2]

### 修复

- **Release APK WebView 桥接（R8 Full Mode）**：在 `proguard-rules.pro` 中保留 `@JavascriptInterface` 注解及公开 `SnifferJsBridge` 类，避免 Release 混淆裁剪 `VEBridge.onEvent`。
- **WebView 线程安全与抖音 WAF 跳转**：在主线程读取 `User-Agent`（修复 `targetSdk 35` 后台线程调用 `WebView.getSettings()` 崩溃）；抖音后台嗅探从 `https://www.douyin.com/video/{id}` 入口进入以通过 JS WAF 并跳转到 `m.douyin.com/share/video/{id}` 获取 `window._ROUTER_DATA` 中的 `play_addr`；拦截非 HTTP(S) 唤端协议（`snssdk1128://`、`aweme://`、`intent://`）；补充 `onRenderProcessGone`、JS 弹窗拦截与 `NonCancellable` WebView 清理。
- **链接提取与短链展开**：`URL_RE` 遇到非 ASCII 字符即停止匹配，避免把紧邻中文分享口令粘到网址末尾；改用 OkHttp `HttpUrl` 解析主机和参数；短链改为逐跳展开并在登录墙/验证码前停止；新增 `sameSite()`、Vimeo 隐私哈希、抖音 `/share/note/` 与 `/share/slides/` 及小红书 `/user/profile/{uid}/{noteId}` 支持。
- **下载器与前台服务加固**：调整 `RandomAccessFile` 与 `coroutineScope` 生命周期避免 `FileChannel` 关闭竞态；Range 探测限定 HTTP 206 并校验 `Content-Range` 偏移量与跨站 Cookie 隔离；新增 `StatFs` 剩余空间检查、EMA 速度平滑、API < 29 的 `MediaScannerConnection` 通知；消除前台服务 5 秒 ANR 路径、支持 Android 15 `onTimeout`、防护 `file://` URI `FileUriExposedException` 并加入单调任务代际编号防止取消竞态。
- **各平台解析与 UI 稳定性**：修复抖音 `\u0026`/`\u003D` 反转义与最高码率 H.264 优选、闲鱼仅含 `mtsVid` 商品与风控页识别、抖音/小红书/TikTok/Reddit/X 纯图文 `NoVideo` 识别、B 站 `?p=N` 分 P 支持、YouTube 渐进式 MP4 优先于 HLS、空剪贴板保护、API 24–28 存储权限、`MainActivity` 旋转重复触发保护以及 ExoPlayer 生命周期暂停与错误提示。

## [1.2.1]

### 修复

- **抖音下载提速（实测 5～6 倍）**：新增独立 HTTP/1.1 多连接下载客户端（`downloadH1`），绕过 HTTP/2 复用导致的抖音 CDN 单连接限速；在 Range 探测阶段一次性解析 302 最终 CDN 地址并复用到所有并发线程；改为自适应工作窃取分片队列（512 KB ～ 2 MB，≥ 512 KB 启用 4～8 线程）。
- **抖音首次自动提取成功率提升**：`SniffHelper.looksLikeMediaUrl()` 新增 `douyinvod.com`、`zjcdn.com` 与 `/video/tos/` 识别；后台 `WebViewSniffer` 升级为真实移动端视口（`390×844`），直接提取水合后的 `window._ROUTER_DATA`、静音触发 `<video>.play()` 并扫描 `performance.getEntriesByType('resource')`，无需手动打开内置浏览器。

## [1.2.0]

### 新增

- Android 多线程 HTTP Range 并发下载器（3～6 线程 `FileChannel` 并发写入 + 256 KB 缓冲写入 `MediaStore`），支持实时下载速度（`MB/s`）显示。
- Android 前台服务（`DownloadService`，`dataSync`）支持切后台与锁屏继续下载，通知栏实时展示进度、支持一键取消与下载完成点击播放。
- 按需启动 ExoPlayer 在线预览（默认先展示封面图，开始下载时自动释放播放器避免与下载争抢带宽和连接数）。

### 修复

- 取消下载或清空输入时立即中断底层连接（`Call.cancel()`），并确保清理残留 `.tmp` 缓存文件与未完成的 `MediaStore` 相册条目。

## [1.1.0]

### 新增

- 独立 Android 客户端（`android/`，Kotlin + Jetpack Compose + OkHttp + Media3 ExoPlayer + WebView 嗅探），纯手机本地运行、无需外部服务端（Release APK 约 2.2 MB）。
- 内置抖音、快手、闲鱼（`m.tb.cn` + H5/PC MTOP）、小红书、B 站、YouTube、TikTok、X (Twitter)、Instagram、Facebook、Reddit、Vimeo 及通用 HTML/直链媒体提取器。
- 支持系统分享菜单（`ACTION_SEND`）直达、应用内 ExoPlayer 预览、保存至系统相册 `Movies/VideoExtractor`，以及本地 Cookie 交互式 WebView 登录/嗅探弹窗。
- 新增 Android JUnit 单元测试与 GitHub Actions 自动构建发布工作流（`.github/workflows/android.yml`），产出 `video-extractor-android.apk`。

## [1.0.0]

### 新增

- 多引擎公开 UGC 视频提取服务（`share-page`、`douyin-browser`、`xianyu`、`yt-dlp`、`videofetch`、`you-get`、`webparser`、`lux`），提供 FastAPI Web 界面与 JSON API（默认端口 `8787`）。
- 闲鱼（`goofish.com` / `2.taobao.com` / `m.tb.cn`）提取器：支持 `m.tb.cn` JS 重定向还原、H5 游客 MTOP 接口（`mtop.taobao.idle.awesome.detail`）、配合本地 Cookie 的 PC MTOP 与高清视频接口（`mtop.idle.cloud.video.query`），以及无头 Chrome 被动捕获兜底。
- 分享链接完整性处理：保留百分号编码路径与签名查询参数，严格校验域名标签边界并规范化末尾 DNS 根点。
- 支持可选本机 Netscape `cookies.txt` 与 `--cookies-from-browser`（`VIDEO_EXTRACTOR_COOKIES` / `VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER`）。
- 内置会员 / DRM 平台拦截清单，拒绝微信视频号登录抓取或 MITM。
- 提供跨平台一键启动脚本（`start.sh`、`start.ps1`、`start.bat`）。
- 新增离线单元测试、URL 完整性测试与 FastAPI 接口测试套件（`tests/`）并接入 CI。

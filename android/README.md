# video-extractor Android

纯手机本地运行的 Android 视频、音频与图片提取应用（Kotlin + Jetpack Compose + OkHttp + 内置 WebView 嗅探 + Media3 ExoPlayer），**不依赖外部服务器**。

解析、下载和媒体预览的 HTTP 客户端直接连接公开地址，并校验实际使用的 DNS 结果和每次重定向。依赖 Android 系统 HTTP 代理的网络可能无法使用这些功能。内置浏览器可拦截回调中可见的非公开地址和不安全链接，Chromium 自行解析 DNS 并管理网络连接。

## 特性

- **纯本地直接提取**：使用手机自身网络 IP，避免云服务器机房 IP 触发平台风控
- **多平台支持**：
  - **抖音**：`iesdouyin.com` 分享页 `_ROUTER_DATA` 解析（自动去 `playwm`）+ WebView 兜底嗅探
  - **快手**：分享页状态解析与高清 MP4 排序 + WebView 兜底嗅探
  - **闲鱼**：支持 `m.tb.cn` 短链 JS 重定向还原、无登录优先 H5 游客 MTOP 接口（`mtop.taobao.idle.awesome.detail`），在内置浏览器登录后自动升级 PC MTOP + UD/HD 视频接口（`mtop.idle.cloud.video.query`）
  - **小红书**：`__INITIAL_STATE__` / `originVideoKey` 解析 + WebView 兜底嗅探
  - **B站**：公开 Web API 直取音画合一渐进式 MP4（无需 FFmpeg）
  - **YouTube**：InnerTube 公开接口（`ANDROID_VR` / `IOS` / `ANDROID`）直取音画合一渐进式 MP4 / HLS
  - **TikTok**：`__UNIVERSAL_DATA_FOR_REHYDRATION__` / `SIGI_STATE` 解析 + WebView 嗅探
  - **X (Twitter)**：官方公开 Syndication JSON + FxTwitter 兜底提取最高码率 MP4
  - **Instagram / Facebook**：公开嵌入页 / 原生高清流提取 + 本地 WebView 登录态嗅探
  - **Reddit / Vimeo**：官方公开帖子 JSON / `player.vimeo.com` 配置接口直取 MP4 / HLS
  - **通用网页**：OpenGraph / HTML5 `<video>` / JSON-LD / 内置浏览器实时嗅探
- **系统分享直达**：在抖音、闲鱼、快手、小红书、B站中点击「分享」发送到本应用，自动开始提取
- **内置浏览器（本地 Cookie）**：遇到风控或登录限制时，可在本机 WebView 内自行登录/验证并实时嗅探视频，Cookie 仅保存在本机 `CookieManager`，可随时一键清除
- **多线程加速 & 后台保活下载**：支持 HTTP Range 3～6 线程并发分片下载、实时速度显示、Android 前台服务后台/锁屏继续下载、通知栏进度与一键取消（自动中断连接并清理残余临时文件/未完成相册条目）
- **按需预览 & 直存相册**：封面按需点击启动 ExoPlayer 预览（不与下载抢带宽和连接数），一键保存到系统相册 `Movies/VideoExtractor`
- **仅公开 UGC**：同样内置 VIP / DRM 与微信视频号拒绝列表，不破解会员、不绕过验证码

## 提取音频（1.5.0）

粘贴公开且有权保存的 HTTPS 链接，点「提取音频」。支持直接保存音频文件，或从可下载的视频文件中提取音轨。手机端暂不支持从 HLS 或 DASH 分段流中单独提取音频。

## 提取图片（1.4.0）

粘贴公开 HTTPS 图片直链或图文页链接，点 **提取图片**。在预览框中按「上一张 / 下一张」逐张浏览，可复制当前图片直链，或点「保存图片」将当前文件保存至相册 `Pictures/VideoExtractor`。系统分享传入的是文字链接，不会把视频自动转为图片。

- 支持 JPEG、PNG、WebP、GIF，按响应内容校验而非依赖扩展名。预览会缩小，动图仅预览静态帧。保存的是本次取得的文件字节，不重新编码，也不保证是平台原始分辨率。
- 通用静态网页优先取 `article img`（`data-original`、`data-src`、`src`），无结果再查 `og:image` / `og:image:url`，最后查 `twitter:image`。社交卡片可能只有封面。按出现顺序去重，最多 30 张。
- 抖音、小红书作品页只读取公开 HTML 已包含且作品 ID 匹配的 `_ROUTER_DATA` / `__INITIAL_STATE__` 图片列表；不会用推荐流或页面封面代替目标图集。仅有动态加载、登录或验证提示时可能无结果。
- 仅解析前 1 MiB HTML，单图上限 12 MiB、最长边 16384 像素、总像素 6400 万。图片功能不读取内置浏览器 Cookie，不绕过访问限制，不支持视频抽帧。仅下载有权使用的内容。

## 本地构建

### 解析与保存的区别

分享链接会先展开到具体作品，再按作品 ID 选择结构化数据；对于抖音、快手等带推荐流的平台，后台 WebView 不再把任意网络请求中的视频当成目标作品。自动提取失败时，可在内置浏览器中播放并预览确认捕获的候选。

取得候选地址后会限量读取媒体头，拒绝 HTTP 错误、网页响应和不正确的分段。此检查不代表整片已解码、音轨已确认或没有水印。保存时还会检查实际文件类型、传输长度和相册发布结果。

当前 HLS/DASH 和不能确认音轨完整性的 Reddit/B站浏览器候选仅供预览或复制，保存按钮会说明原因。B站无效分P、连续多段 `durl` 和仅有分离轨道时会明确停止，不会把第一集、第一段或静音视频当作完整结果保存。

### 构建命令

需要 JDK 17+ 与 Android SDK（`compileSdk 35`）：

```bash
cd android
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

生成的 APK 位于：

```text
android/app/build/outputs/apk/release/app-release.apk
```

> 未配置签名环境变量时，Release 构建默认使用调试签名，方便直接安装测试；如需正式签名，设置环境变量 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。

### CI 发布签名

普通推送和 PR 只生成测试 APK。发布或从 `main` 手动签名时，工作流从与测试相同的提交构建发布 APK。手动指定标签会从该标签重新构建。

将 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和 `ANDROID_KEY_PASSWORD` 迁移到受保护的 GitHub Actions 环境 `android-release`，并移除同名的仓库级密钥。为环境限定 `main` 与获准的发布标签。发布步骤单独持有附件写权限。

# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html) where tagged.

## [1.2.4] - 2026-12-06

### Fixed

- **Douyin share-page guest `ttwid` bootstrap (Android & Web)**: register an anonymous guest `ttwid` cookie (never sending user cookies) scoped strictly to Douyin share hosts so `iesdouyin.com` / `m.douyin.com` reliably hydrate `videoInfoRes` on the first request, with immediate `Set-Cookie: ttwid` retry and stale-cookie refresh fallbacks.
- **Douyin dewatermark 404 fix & fallbacks**: rewrite `m.douyin.com/aweme/v1/playwm/` to `aweme.snssdk.com/aweme/v1/play/` (avoiding HTTP 404 on `m.douyin.com`), add `play_addr.uri` / `bit_rate` fallbacks, filter static `.js`/`.css`/image assets from `douyin-browser` candidates, and reload Douyin `/share/` pages once in WebView / headless browser if the initial load omitted `videoInfoRes`.

### Validation

- Added offline regression tests for anonymous `ttwid` registration, `Set-Cookie` retry fallback, `m.douyin.com` dewatermark rewriting, `play_addr.uri` fallback, and browser static-asset filtering across Python (`pytest`) and Android (`testDebugUnitTest`).

## [1.2.3] - 2026-12-05

### Fixed

- Preserve both Android and Web/API. Expand common Facebook/Instagram/TikTok share formats and other first-party content URLs without losing signed parameters or allowing arbitrary redirectors into opaque engines.
- Match structured Douyin/Kuaishou/TikTok/Xiaohongshu/Instagram/Facebook data to the requested item; preserve X video attachment selection and stop accepting unrelated page advertisements as media. Automatic Android WebView fallback uses structured target data on these recommendation-heavy platforms.
- Reuse a share parser's verified expansion when scheduling remaining Web engines. Normalize ordinary Vimeo video pages to the same-ID player entry, preserving privacy hashes.
- Check bounded media bytes before accepting direct candidates; HTTP errors, HTML/JSON disguised as video and partial range responses no longer count as usable direct results. Web merge metadata, unavailable previews and readable manifests are reported separately from completed downloads.
- Keep original authentication errors instead of replacing every failure with a Cookie prompt. Report the Douyin browser engine unavailable when its browser executable is absent.
- Android preserves Bilibili part selection and refuses invalid parts, multi-segment or separate-track results instead of silently saving the first segment. Reddit tracks with missing or uncertain audio and HLS/DASH are explicitly preview-only; saving remains available for supported complete single-file candidates.
- Recheck media type, response lengths and storage publication before reporting a saved file. Re-evaluate Android Cookie scope for redirect targets and each playback resource; reject HTTPS downgrades.

### Validation

- Added offline regression cases for route selection, safe short-link recovery, target identity, media response checks, Cookie scope and download completeness. These checks do not certify every platform's current availability, full decoding or watermark status.

## [1.2.2]

### Fixed

- **Release APK WebView bridge (R8 full-mode)**: kept `@JavascriptInterface` annotations and public `SnifferJsBridge` class in `proguard-rules.pro` so release builds never strip `VEBridge.onEvent`.
- **WebView thread-safety & Douyin WAF redirect**: captured `User-Agent` on the Main thread (fixing background-thread `WebView.getSettings()` crashes on `targetSdk 35`); started Douyin background sniffing at `https://www.douyin.com/video/{id}` so Douyin completes its JS WAF check and redirects to `m.douyin.com/share/video/{id}` with `play_addr` in `window._ROUTER_DATA`; blocked non-HTTP(S) deep-link schemes (`snssdk1128://`, `aweme://`, `intent://`); added `onRenderProcessGone`, JS dialog handlers, and `NonCancellable` WebView cleanup.
- **URL extraction & short-link expansion**: stopped `URL_RE` at non-ASCII characters so adjacent Chinese share text is never glued onto URLs; switched host/query parsing to OkHttp `HttpUrl`; made short-link expansion hop-by-hop stopping before login/captcha walls; added `sameSite()`, Vimeo privacy hash, Douyin `/share/note/` & `/share/slides/`, and Xiaohongshu `/user/profile/{uid}/{noteId}` support.
- **Downloader & Foreground Service hardening**: inverted `RandomAccessFile` / `coroutineScope` lifetime to prevent `FileChannel` close races; restricted Range probing to HTTP 206 with `Content-Range` offset validation and cross-host cookie isolation; added `StatFs` free-space check, EMA speed smoothing, and `MediaScannerConnection` for API < 29; eliminated FGS 5-second ANR paths, added Android 15 `onTimeout`, guarded `file://` URIs against `FileUriExposedException`, and added monotonic job generation tracking to prevent multi-download cancellation races.
- **Extractors & UI reliability**: fixed `\u0026`/`\u003D` unescaping and highest-bitrate H.264 selection in Douyin, `mtsVid`-only items and punish HTML detection in Xianyu, image-only `NoVideo` detection across Douyin/Xiaohongshu/TikTok/Reddit/X, Bilibili `?p=N` multi-part support, YouTube progressive-before-HLS fallback, clipboard empty-item crash guard, API 24–28 `WRITE_EXTERNAL_STORAGE` runtime permission, `MainActivity` share-intent rotation guard, and ExoPlayer lifecycle pause + error overlay.

## [1.2.1]

### Fixed

- **Douyin download speed (5x–6x faster)**: added dedicated HTTP/1.1 multi-socket download client (`downloadH1`) to bypass per-TCP-connection CDN throttling caused by HTTP/2 multiplexing, reused the resolved 302 CDN URL once during probe (`Range: bytes=0-1`), and switched to an adaptive work-stealing segment queue (4–8 workers for files ≥ 512 KB).
- **Douyin first-try auto extraction**: added `douyinvod.com`, `zjcdn.com`, and `/video/tos/` CDN recognition, hydrated `window._ROUTER_DATA` capture, muted `<video>` play nudge, `performance.getEntriesByType('resource')` scanning, and real mobile viewport layout in background `WebViewSniffer` so Douyin no longer requires opening the interactive browser.

## [1.2.0]

### Added

- Android multi-threaded HTTP Range parallel downloader (3–6 concurrent threads via `FileChannel` + 256 KB buffered `MediaStore` writes) with live download speed (`MB/s`) display.
- Android Foreground Service (`DownloadService`, `dataSync`) for background/screen-off downloads with live notification progress bar, Cancel action, and tap-to-play completion notification.
- On-demand ExoPlayer preview (shows cover thumbnail first and releases player before download to avoid CDN bandwidth/connection contention).

### Fixed

- Instant socket cancellation (`Call.cancel()`) and guaranteed cleanup of partial `.tmp` cache files and incomplete `MediaStore` entries when cancelling or clearing an active download.

## [1.1.0]

### Added

- Standalone Android APK (`android/`, Kotlin + Jetpack Compose + OkHttp + Media3 ExoPlayer + WebView sniffer) running fully on-device without a backend server (~2.2 MB Release APK).
- On-device native extractors for Douyin, Kuaishou, Xianyu (`m.tb.cn` + H5/PC MTOP), Xiaohongshu, Bilibili, YouTube, TikTok, X (Twitter), Instagram, Facebook, Reddit, Vimeo, and generic HTML/direct media.
- System Share menu (`ACTION_SEND`) integration, in-app ExoPlayer preview, MediaStore gallery download (`Movies/VideoExtractor`), and interactive local WebView login/sniffer dialog.
- Android JUnit test suite (16 tests) and GitHub Actions workflow (`.github/workflows/android.yml`) building and publishing `video-extractor-android.apk`.

## [1.0.0]

### Added

- Multi-engine public UGC video extractor (`share-page`, `douyin-browser`, `xianyu`, `yt-dlp`, `videofetch`, `you-get`, `webparser`, `lux`) with FastAPI Web UI and JSON API on port 8787.
- Xianyu (闲鱼 / `goofish.com` / `2.taobao.com` / `m.tb.cn`) extractor supporting `m.tb.cn` JS redirect expansion, H5 guest MTOP API (`mtop.taobao.idle.awesome.detail`), PC MTOP + UD/HD video query (`mtop.idle.cloud.video.query`) with scoped local cookies, and headless Chrome passive capture fallback.
- Share URL integrity handling: preserves percent-encoded paths and signed query parameters, enforces strict domain-label host boundaries, and normalizes trailing DNS root dots.
- Optional local Netscape `cookies.txt` and `--cookies-from-browser` support (`VIDEO_EXTRACTOR_COOKIES` / `VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER`).
- Explicit VIP / DRM host block list and refusal of WeChat Channels login/MITM capture.
- Cross-platform startup scripts (`start.sh`, `start.ps1`, `start.bat`) with automatic `lux` binary bootstrap.
- Offline unit, URL integrity, and FastAPI endpoint test suites (`tests/test_core.py`, `tests/test_url_integrity.py`, `tests/test_xianyu.py`) executed in CI.

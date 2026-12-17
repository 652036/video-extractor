# video-extractor

Paste a public share link to extract a video or browse and save individual images. Available as a **standalone Android APK** and a **desktop Web / API server**.

<p align="center">
  <a href="../../README.md">简体中文</a> ·
  <a href="../en/README.md">EN</a> ·
  <a href="../ja/README.md">ja</a> ·
  <a href="../ko/README.md">ko</a> ·
  <a href="../es/README.md">es</a> ·
  <a href="../fr/README.md">fr</a> ·
  <a href="../de/README.md">de</a> ·
  <a href="../pt-BR/README.md">pt-BR</a> ·
  <a href="../ru/README.md">ru</a> ·
  <a href="../ar/README.md">ar</a>
</p>

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](../../LICENSE)
[![Python](https://img.shields.io/badge/Python-3.10%2B-blue.svg)](https://www.python.org/)
[![FastAPI](https://img.shields.io/badge/FastAPI-0.141-009688.svg)](https://fastapi.tiangolo.com/)

**Public UGC only.** Membership / DRM platforms (Tencent Video, iQIYI, Youku, Mango TV, Netflix, Disney+, HBO, Prime Video, Spotify, Hulu, and similar) are refused before any extractor runs. This project does not steal logins, phish cookies, or MITM WeChat Channels.

## Android App (Standalone On-Device)

A standalone Kotlin / Jetpack Compose Android app lives in [android/](../../android/) — runs directly on your phone without a backend server. Download the APK from [Releases](https://github.com/652036/video-extractor/releases) or see [android/README.md](../../android/README.md) to build from source.

- Image mode: public HTTPS image links, article images and social previews. Save individual files under `Pictures/VideoExtractor`.
- Video support: Douyin, Kuaishou, Xianyu, Xiaohongshu, Bilibili, YouTube, TikTok, X (Twitter), Instagram, Facebook, Reddit, Vimeo, and generic web videos
- Accepts Android Share intents (`ACTION_SEND`) directly from other apps
- Multi-threaded Range downloads, Foreground Service for background/screen-off downloads, on-demand ExoPlayer preview, and direct save to Gallery (`Movies/VideoExtractor`)
- Built-in interactive WebView when login or verification is needed (cookies stay strictly local and can be cleared in one tap)

## Desktop Web UI & API

For videos, the FastAPI server races multiple extractors in parallel (`share-page`, `douyin-browser`, `xianyu`, `yt-dlp`, `videofetch`, `you-get`, `webparser`, `lux`) — the first valid result wins and the rest are cancelled.

### Images

Paste a public image or post URL and select **提取图片**. Browse with 上一张 / 下一张, then select 下载图片 to save the current preview unchanged. Ctrl / ⌘ + Enter still extracts videos.

The web app supports JPEG, PNG, WebP and GIF up to 16 MiB each. It lists up to 30 distinct candidates in source order. It prefers a matching public gallery embedded as JSON on some Douyin or Xiaohongshu posts, then article images, then Open Graph or Twitter metadata. The latter may be just a cover. Original resolution is not guaranteed. This mode does not capture video frames, execute website scripts or use local cookies.

### Quick Start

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
# or: start.bat
```

Open **http://127.0.0.1:8787**.

`start.sh` / `start.ps1` also try to install optional engines (`videofetch`, `you-get`, Playwright). An administrator must explicitly install `lux` at `bin/lux` (`bin/lux.exe` on Windows) and set `VIDEO_EXTRACTOR_LUX_SHA256` to the trusted binary's SHA-256; the launchers only verify that file and never download an executable.

**Manual install**

```bash
python3 -m venv .venv
# Windows: py -3 -m venv .venv && .venv\Scripts\activate
source .venv/bin/activate
pip install -r requirements.txt
# optional: pip install videofetch you-get
python -m uvicorn app.main:app --host 0.0.0.0 --port 8787
```

`ffmpeg` should be on `PATH` for `yt-dlp` audio/video muxing:

```bash
# macOS
brew install ffmpeg

# Debian / Ubuntu
sudo apt-get install ffmpeg

# Windows
winget install --id Gyan.FFmpeg -e
# or: choco install ffmpeg
```

## API

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/images` | JSON `{"url":"..."}` for public images, no cookies |
| `GET` | `/api/images?job=...&index=1` | Get one image via its returned `download_url` |
| `POST` | `/api/parse` | Body `{"url":"..."}` or multipart (`url`, optional `cookies_file`, `cookies_from_browser`) |
| `GET` | `/api/download?job=...` | Attachment download for a parse job |
| `GET` | `/api/preview?job=...` | Stream preview for a job |
| `GET` | `/api/health` | Engine + ffmpeg status; cookie flags only say *configured*, never contents |
| `GET` | `/api/engines` | Engine list |
| `GET` | `/api/docs` | OpenAPI UI |

Image results have `media_type: "image"`, `source` (`direct`, `gallery`, `article` or `metadata`) and an ordered `images` array with one-based `index` and same-origin `download_url`. Jobs last up to 15 minutes. Each file is checked when requested.

Video success payload includes `ok`, `title`, `ext`, `filesize`, `thumbnail`, `extractor`, `platform`, `download_url`, `direct_url`, `preview_url`, `job`. Guest blocks may return `{ok:false, needs_cookie:true, hint:"..."}`.

Timeouts: ~25s per engine, ~30s overall; Douyin/Kuaishou first race `share-page` + `webparser` + `lux` + `douyin-browser` (~25s), overall up to ~95s.

## Supported Platforms & Limits

| Engine | Typical sites | Notes |
|---|---|---|
| **share-page** | Douyin, Kuaishou | Guest share-page HTML (`_ROUTER_DATA` / `__APOLLO_STATE__`); no login cookie |
| **douyin-browser** | Douyin | Headless Chrome; captures CDN video from share pages |
| **xianyu** | Xianyu (`goofish.com` / `2.taobao.com` / `m.tb.cn`) | Direct MTOP API (H5 guest first; PC + UD/HD query when cookies supplied) + headless Chrome passive capture |
| **yt-dlp** | YouTube, Bilibili, TikTok, Instagram, X, Facebook, Reddit, Weibo, Vimeo, … | Follow [yt-dlp supported sites](https://github.com/yt-dlp/yt-dlp/blob/master/supportedsites.md) |
| **videofetch** | Douyin, Kuaishou, Xiaohongshu, Bilibili, … | Public-UGC clients only; VIP movie clients disabled |
| **you-get** | Some CN / social sites | Extra fallback parser |
| **webparser** | Douyin, Kuaishou | Keyless public JSON helpers |
| **lux** | Douyin, Kuaishou | Local `bin/lux` binary; fallback only |

Platform APIs change often; occasional parse failures are normal:

- **Douyin**: datacenter IPs often lack `play_addr` on share pages; residential networks or the Android app work much more reliably.
- **Kuaishou**: `yt-dlp` has no Kuaishou extractor; `v.kuaishou.com` short links often expire.
- **Xianyu**: works anonymously via H5 MTOP on residential IPs; datacenter IPs often hit Alibaba risk control, and PC UD/HD quality requires local cookies.
- **Vimeo / YouTube**: some IPs trigger login or bot checks; supply optional local cookies.

## Optional Cookies

Some sites restrict anonymous access. You can provide a local Netscape `cookies.txt` file or use `--cookies-from-browser` (used only for the current task).

**CLI**

```bash
# macOS / Linux
./start.sh --cookies /path/to/cookies.txt
./start.sh --cookies-from-browser chrome

# Windows PowerShell
.\start.ps1 -Cookies C:\path\to\cookies.txt
.\start.ps1 -CookiesFromBrowser chrome
```

**Environment**

```bash
export VIDEO_EXTRACTOR_COOKIES=/path/to/cookies.txt
export VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER=chrome
./start.sh
```

**Web / API**

Expand "Local Cookies" on the page and upload a Netscape `cookies.txt` file (e.g. via [Get cookies.txt LOCALLY](https://chromewebstore.google.com/detail/get-cookiestxt-locally/cclelndahbckbenkjhflpdbgdldlbecc)) or set `cookies_from_browser`. JSON cookie exports are not supported.

## Documentation

- Architecture: [../architecture.md](../architecture.md) ([简体中文](../zh-CN/architecture.md))
- Docs index: [../README.md](../README.md)
- Changelog: [../../CHANGELOG.md](../../CHANGELOG.md)
- Contributing: [../../CONTRIBUTING.md](../../CONTRIBUTING.md) · Security: [../../SECURITY.md](../../SECURITY.md)

## License & Disclaimer

[Apache License 2.0](../../LICENSE) — Copyright 2026 652036. Third-party engines remain under their own licenses; see [../../NOTICE](../../NOTICE).

Download only public content you have the right to save, and follow each platform's terms and local laws.

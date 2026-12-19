# Architecture

`video-extractor` is a small FastAPI app that turns a public share text or URL into a downloadable media file.

## Image requests

`POST /api/images` uses a separate, cookie-free path in `app/images.py`. It probes direct images or parses up to 2 MiB of static HTML. A separate in-memory job holds up to 30 URLs for 15 minutes; video endpoints cannot resolve these IDs. `GET /api/images` rechecks each hop with the pinned network policy and validates MIME, size and raster signatures before returning an attachment. The UI previews and saves the same local Blob, revoking it when the selection changes.

## Request flow

1. **UI / API** — `static/` is served at `/`. `POST /api/parse` accepts JSON or multipart (optional Netscape cookies).
2. **Normalize** — `app/extract.py` / `app/urls.py` pull the first `http(s)` URL from share slogans, expand short links, and refuse VIP/DRM hosts (`app/config.py` `BLOCKED_HOSTS`) plus WeChat Channels MITM-style targets.
3. **Staged race** — Available engines from `app/engines/` run in stages. For Douyin/Kuaishou, `share-page`, `webparser`, `lux`, and `douyin-browser` race early so a yt-dlp `needs cookie` cannot consume the whole budget. For Xianyu (`goofish.com` / `2.taobao.com` / `m.tb.cn`), the dedicated `xianyu` engine runs directly (H5 guest MTOP API + headless Chrome passive capture, upgrading to PC UD/HD when cookies are supplied) and skips `yt-dlp`. Core engines (`yt-dlp`, `videofetch`, `you-get`) run next for other sites; fallbacks may run again. First `ok` wins; others are cancelled.
4. **Job** — Success creates a short-lived job in `app/jobs.py` with metadata and optional `direct_url`.
5. **Materialize** — `GET /api/download` / `/api/preview` call `app/download.py` (yt-dlp + ffmpeg merge when needed). Cookies stay scoped via `app/cookies.py` and are never fetched from websites for you.

## Engines (honest)

| Name | Role |
|---|---|
| `share-page` | Guest HTML parse for Douyin/Kuaishou share pages |
| `douyin-browser` | Headless Chrome network capture on `iesdouyin.com/share/video/{id}/` |
| `xianyu` | Direct MTOP API (H5 guest / PC UD-HD) + headless Chrome passive capture for Xianyu (`goofish.com` / `m.tb.cn`) |
| `yt-dlp` | Broad site coverage |
| `videofetch` | Extra CN short-video clients (public UGC allow-list only) |
| `you-get` | Additional fallback |
| `webparser` | Keyless public JSON helpers |
| `lux` | Optional local `bin/lux` binary |

Timeouts live in `app/config.py` (`ENGINE_TIMEOUT`, `OVERALL_TIMEOUT`, `CN_OVERALL_TIMEOUT`, `BROWSER_TIMEOUT`).

## What this is not

No membership unlock, DRM decrypt, login theft, cookie phishing, or WeChat Channels middleman. Optional cookies are user-supplied Netscape files or local `--cookies-from-browser` only.

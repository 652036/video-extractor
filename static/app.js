
const $ = (id) => document.getElementById(id);

async function loadHealth() {
  try {
    const r = await fetch("/api/health");
    const data = await r.json();
    const ul = $("engines");
    ul.innerHTML = "";
    for (const e of data.engines || []) {
      const li = document.createElement("li");
      li.className = e.available ? "on" : "off";
      li.textContent = `${e.name}${e.version ? " " + e.version : ""}${e.available ? "" : "（未安装）"}`;
      ul.appendChild(li);
    }
    if (data.ffmpeg) {
      const li = document.createElement("li");
      li.className = "on";
      li.textContent = "ffmpeg";
      ul.appendChild(li);
    } else {
      const mp3Opt = document.querySelector('#audioFormat option[value="mp3"]');
      if (mp3Opt) mp3Opt.textContent = "MP3（未检测到 ffmpeg）";
    }
    if (data.cookies && data.cookies.file_configured) {
      const li = document.createElement("li");
      li.className = "on";
      li.textContent = "cookies 文件已配置";
      ul.appendChild(li);
    }
    if (data.cookies && data.cookies.browser_configured) {
      const li = document.createElement("li");
      li.className = "on";
      li.textContent = "cookies_from_browser 已配置";
      ul.appendChild(li);
    }
  } catch (err) {
    $("engines").innerHTML = "<li class='off'>健康检查失败</li>";
  }
}

function fmtSize(n) {
  if (!n) return "大小未知";
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  return (n / 1024 / 1024).toFixed(1) + " MB";
}

let lastDirectUrl = "";
let currentJob = "";
let currentAudioJob = "";
let currentAudioDirectUrl = "";
let currentAudioExt = "m4a";
let activeAudioDownload = null;
let currentThumbnail = "";
let previewCollapsed = false;
let isParsing = false;
let activeDownload = null;
let dlTimer = null;
let previewHintSeq = 0;

function setLiveText(el, message) {
  if (!el) return;
  if (message && el.textContent === message) {
    el.textContent = "";
    requestAnimationFrame(() => {
      el.textContent = message;
    });
    return;
  }
  el.textContent = message || "";
}

function announceStatus(kind, message) {
  const polite = $("status");
  const alertEl = $("statusError");
  if (kind === "clear") {
    polite.className = "status";
    polite.textContent = "";
    alertEl.textContent = "";
    return;
  }
  if (kind === "error") {
    polite.className = "status";
    polite.textContent = "";
    setLiveText(alertEl, message);
    return;
  }
  alertEl.textContent = "";
  polite.className = kind === "ok" ? "status ok" : "status";
  setLiveText(polite, message);
}

function clearUrlError() {
  const input = $("url");
  input.removeAttribute("aria-invalid");
  input.removeAttribute("aria-describedby");
  if ($("statusError").textContent === "请先粘贴链接或分享口令") {
    $("statusError").textContent = "";
  }
}

function stopDownloadTimer() {
  if (dlTimer !== null) {
    clearInterval(dlTimer);
    dlTimer = null;
  }
}

function resetDownloadFeedback() {
  activeDownload?.abort();
  activeDownload = null;
  stopDownloadTimer();
  const dl = $("dl");
  dl.removeAttribute("aria-busy");
  dl.removeAttribute("aria-disabled");
  dl.textContent = "下载视频";
  $("dlProgress").hidden = true;
  $("dlElapsed").textContent = "";
  $("dlStatus").textContent = "";
  $("dlErrorBox").classList.remove("visible");
  $("dlErrorActions").hidden = true;
  $("dlError").textContent = "";
}

function resetPreview() {
  previewHintSeq += 1;
  const preview = $("preview");
  preview.onerror = null;
  preview.pause();
  preview.removeAttribute("src");
  preview.removeAttribute("poster");
  preview.setAttribute("aria-label", "视频预览");
  preview.load();
  preview.hidden = true;
  const toggle = $("togglePreview");
  toggle.hidden = true;
  toggle.setAttribute("aria-expanded", "true");
  toggle.textContent = "收起预览";
  $("previewHint").textContent = "";
  $("thumb").hidden = true;
  currentThumbnail = "";
  previewCollapsed = false;
}

$("url").addEventListener("input", () => {
  clearUrlError();
});

$("paste").onclick = async () => {
  clearUrlError();
  try {
    const text = await navigator.clipboard.readText();
    if (!text || !text.trim()) {
      announceStatus("info", "剪贴板为空");
      return;
    }
    $("url").value = text;
    announceStatus("ok", "已粘贴剪贴板内容");
  } catch {
    announceStatus("error", "无法读取剪贴板，请手动粘贴");
    $("url").focus();
  }
};

$("clear").onclick = () => {
  clearUrlError();
  $("url").value = "";
  $("url").focus();
};

$("url").addEventListener("keydown", (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
    e.preventDefault();
    if (!isParsing) {
      $("parse").click();
    }
  }
});

$("copyDirect").onclick = async () => {
  if (!lastDirectUrl) return;
  const btn = $("copyDirect");
  try {
    await navigator.clipboard.writeText(lastDirectUrl);
    btn.textContent = "已复制";
    announceStatus("ok", "已复制直链");
    setTimeout(() => {
      btn.textContent = "复制直链";
    }, 1500);
  } catch {
    btn.textContent = "复制失败";
    announceStatus("info", "复制失败，请手动复制");
    setTimeout(() => {
      btn.textContent = "复制直链";
    }, 1500);
  }
};

$("togglePreview").onclick = () => {
  const preview = $("preview");
  const toggle = $("togglePreview");
  const thumb = $("thumb");
  if (!previewCollapsed) {
    previewCollapsed = true;
    preview.pause();
    preview.hidden = true;
    toggle.setAttribute("aria-expanded", "false");
    toggle.textContent = "展开预览";
    if (currentThumbnail) {
      thumb.src = currentThumbnail;
      thumb.hidden = false;
    }
  } else {
    previewCollapsed = false;
    preview.hidden = false;
    toggle.setAttribute("aria-expanded", "true");
    toggle.textContent = "收起预览";
    thumb.hidden = true;
  }
  toggle.focus();
};

function triggerAttachmentDownload(url, filename) {
  const a = document.createElement("a");
  a.href = url;
  if (filename) {
    a.setAttribute("download", filename);
  } else {
    a.setAttribute("download", "");
  }
  a.style.display = "none";
  document.body.appendChild(a);
  a.click();
  a.remove();
}

function showDownloadError(message, focusTargetId) {
  $("dlStatus").textContent = "";
  $("dlErrorBox").classList.add("visible");
  $("dlErrorActions").hidden = false;
  setLiveText($("dlError"), message);
  const target = $(focusTargetId || "dlRetry");
  if (target && document.activeElement === $("dl")) target.focus();
}

function formatPrepareError(status, detail) {
  if (status === 404) {
    return {
      message: detail || "任务不存在或已过期，请重新解析",
      focusTarget: "dlReparse",
    };
  }
  if (status === 429) {
    return {
      message: detail || "当前下载请求较多，请稍后重试",
      focusTarget: "dlRetry",
    };
  }
  if (status === 502) {
    return {
      message: detail || "上游视频下载失败，可重试下载或重新解析",
      focusTarget: "dlRetry",
    };
  }
  if (status === 504) {
    return {
      message: detail || "准备视频超时，请重试下载或重新解析",
      focusTarget: "dlRetry",
    };
  }
  return {
    message: detail || `准备下载失败（HTTP ${status}）`,
    focusTarget: "dlRetry",
  };
}

async function startDownload() {
  if (activeDownload || !currentJob) return;
  const job = currentJob;
  const controller = new AbortController();
  activeDownload = controller;
  const dl = $("dl");
  if (document.activeElement === $("dlRetry")) dl.focus();
  dl.setAttribute("aria-busy", "true");
  dl.setAttribute("aria-disabled", "true");
  dl.textContent = "正在准备下载…";
  $("dlErrorBox").classList.remove("visible");
  $("dlErrorActions").hidden = true;
  $("dlError").textContent = "";
  $("dlProgress").hidden = false;
  const startedAt = Date.now();
  $("dlElapsed").textContent = "已等待 0s";
  stopDownloadTimer();
  dlTimer = setInterval(() => {
    const secs = Math.floor((Date.now() - startedAt) / 1000);
    $("dlElapsed").textContent = `已等待 ${secs}s`;
  }, 1000);
  setLiveText($("dlStatus"), "正在服务器准备视频文件，请稍候…");

  try {
    const r = await fetch("/api/download/prepare", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ job }),
      signal: controller.signal,
    });
    let data = null;
    try {
      data = await r.json();
    } catch {
      data = null;
    }
    if (activeDownload !== controller) return;
    if (!r.ok || !data || !data.ok) {
      const detail = data && (data.detail || data.error);
      const errInfo = formatPrepareError(r.status, detail);
      showDownloadError(errInfo.message, errInfo.focusTarget);
      return;
    }
    const downloadUrl = `/api/download?job=${encodeURIComponent(job)}`;
    if (data.download_url !== downloadUrl) {
      showDownloadError("下载地址无效，请重试下载或重新解析", "dlRetry");
      return;
    }
    const readyMsg = data.filename
      ? `准备完成，正在保存 ${data.filename}`
      : "准备完成，正在开始下载";
    setLiveText($("dlStatus"), readyMsg);
    triggerAttachmentDownload(downloadUrl, data.filename);
  } catch (err) {
    if (activeDownload === controller) {
      showDownloadError("网络错误，无法准备下载：" + err, "dlRetry");
    }
  } finally {
    if (activeDownload === controller) {
      activeDownload = null;
      stopDownloadTimer();
      $("dlProgress").hidden = true;
      $("dlElapsed").textContent = "";
      dl.removeAttribute("aria-busy");
      dl.removeAttribute("aria-disabled");
      dl.textContent = "下载视频";
    }
  }
}

$("dl").onclick = () => {
  startDownload();
};

$("dlRetry").onclick = () => {
  startDownload();
};

$("dlReparse").onclick = () => {
  $("parse").focus();
  $("parse").click();
};

let imageController = null;
let imageObjectUrl = "";
let gallery = [];
let currentImage = 0;
let imageStatusSeq = 0;

function clearImage() {
  imageStatusSeq += 1;
  imageController?.abort();
  imageController = null;
  $("imageStatus").textContent = "";
  $("imageErrorBox").classList.remove("visible");
  $("imageErrorActions").hidden = true;
  $("imageError").textContent = "";
  $("imageView").hidden = true;
  $("imageView").removeAttribute("src");
  $("imageSave").hidden = true;
  $("imageSave").removeAttribute("href");
  if (imageObjectUrl) URL.revokeObjectURL(imageObjectUrl);
  imageObjectUrl = "";
}

function showImageError(message, focusTargetId) {
  imageStatusSeq += 1;
  $("imageStatus").textContent = "";
  $("imageErrorBox").classList.add("visible");
  $("imageErrorActions").hidden = false;
  setLiveText($("imageError"), message);
  const galleryEl = $("gallery");
  const active = document.activeElement;
  const focusInsideGallery =
    galleryEl && !galleryEl.hidden && active && galleryEl.contains(active);
  const target = $(focusTargetId || "imageRetry");
  if (target && focusInsideGallery) target.focus();
}

function formatImageError(status, detail) {
  if (status === 404) {
    return {
      message: detail || "图片不存在或已过期，请重新提取",
      focusTarget: "imageReparse",
    };
  }
  if (status === 429) {
    return {
      message: detail || "当前图片请求较多，请稍后重试",
      focusTarget: "imageRetry",
    };
  }
  if (status === 502) {
    return {
      message: detail || "上游图片加载失败，可重试加载或重新提取",
      focusTarget: "imageRetry",
    };
  }
  return {
    message: detail || `加载失败（HTTP ${status}）`,
    focusTarget: "imageRetry",
  };
}

async function showImage(index, options = {}) {
  if (!gallery[index]) return;
  const errorActions = $("imageErrorActions");
  const active = document.activeElement;
  if (errorActions && active && errorActions.contains(active)) {
    $("galleryTitle").focus();
  }
  clearImage();
  currentImage = index;
  const controller = new AbortController();
  imageController = controller;
  const label = `第 ${index + 1} / ${gallery.length} 张`;
  $("imagePrev").setAttribute("aria-disabled", String(index === 0));
  $("imageNext").setAttribute("aria-disabled", String(index + 1 === gallery.length));
  const status = $("imageStatus");
  const loadingText = `${label} · 加载中…`;
  if (options.deferStatus) {
    const seq = ++imageStatusSeq;
    requestAnimationFrame(() => {
      if (seq !== imageStatusSeq || $("gallery").hidden) return;
      setLiveText(status, loadingText);
    });
  } else {
    imageStatusSeq += 1;
    setLiveText(status, loadingText);
  }
  try {
    const response = await fetch(gallery[index].download_url, { signal: controller.signal });
    if (!response.ok) {
      let data = null;
      try {
        data = await response.json();
      } catch {
        data = null;
      }
      if (controller.signal.aborted) return;
      const detail = data && (data.detail || data.error);
      const errInfo = formatImageError(response.status, detail);
      showImageError(`${label} · ${errInfo.message}`, errInfo.focusTarget);
      return;
    }
    const blob = await response.blob();
    const ext = { "image/jpeg": "jpg", "image/png": "png", "image/gif": "gif", "image/webp": "webp" }[blob.type];
    if (controller.signal.aborted) return;
    if (!ext) throw new Error("不支持的图片格式");
    const view = $("imageView");
    view.alt = `图片预览：${label}`;
    imageObjectUrl = URL.createObjectURL(blob);
    view.src = imageObjectUrl;
    await view.decode();
    if (controller.signal.aborted) return;
    view.hidden = false;
    const save = $("imageSave");
    save.href = imageObjectUrl;
    save.download = `image-${String(index + 1).padStart(2, "0")}.${ext}`;
    save.hidden = false;
    imageStatusSeq += 1;
    setLiveText(status, `${label} · ${ext.toUpperCase()} · ${fmtSize(blob.size)}`);
  } catch {
    if (!controller.signal.aborted) {
      showImageError(`${label} · 图片无法显示，请重试加载或重新提取`, "imageRetry");
    }
  }
}

$("imagePrev").onclick = () => showImage(currentImage - 1);
$("imageNext").onclick = () => showImage(currentImage + 1);
$("imageRetry").onclick = () => showImage(currentImage);
$("imageReparse").onclick = () => {
  if (!$("url").value.trim()) {
    $("url").focus();
    return;
  }
  $("parseImages").focus();
  parseMedia("image");
};
$("parseImages").onclick = () => parseMedia("image");
$("parseAudio").onclick = () => parseMedia("audio");
$("parse").onclick = () => parseMedia("video");

function resetAudioResult() {
  activeAudioDownload?.abort();
  activeAudioDownload = null;
  currentAudioJob = "";
  currentAudioDirectUrl = "";
  currentAudioExt = "m4a";
  const preview = $("audioPreview");
  preview.onerror = null;
  preview.pause();
  preview.removeAttribute("src");
  preview.setAttribute("aria-label", "音频预览");
  preview.load();
  preview.hidden = true;
  $("audioPreviewHint").textContent = "";
  $("audioCopyDirect").hidden = true;
  const dl = $("audioDl");
  dl.removeAttribute("aria-busy");
  dl.removeAttribute("aria-disabled");
  dl.textContent = "下载音频";
  $("audioDlStatus").textContent = "";
  $("audioDlErrorBox").classList.remove("visible");
  $("audioDlErrorActions").hidden = true;
  $("audioDlError").textContent = "";
  $("audioResult").hidden = true;
}

$("audioCopyDirect").onclick = async () => {
  if (!currentAudioDirectUrl) return;
  const btn = $("audioCopyDirect");
  try {
    await navigator.clipboard.writeText(currentAudioDirectUrl);
    btn.textContent = "已复制";
    announceStatus("ok", "已复制音频直链");
    setTimeout(() => { btn.textContent = "复制直链"; }, 1500);
  } catch {
    btn.textContent = "复制失败";
    announceStatus("info", "复制失败，请手动复制");
    setTimeout(() => { btn.textContent = "复制直链"; }, 1500);
  }
};

function showAudioDownloadError(message, focusTargetId) {
  $("audioDlStatus").textContent = "";
  $("audioDlErrorBox").classList.add("visible");
  $("audioDlErrorActions").hidden = false;
  setLiveText($("audioDlError"), message);
  const target = $(focusTargetId || "audioDlRetry");
  if (target && document.activeElement === $("audioDl")) target.focus();
}

function formatAudioPrepareError(status, detail) {
  if (status === 404) {
    return {
      message: detail || "音频任务不存在或已过期，请重新提取",
      focusTarget: "audioDlReparse",
    };
  }
  if (status === 429) {
    return {
      message: detail || "当前音频下载请求较多，请稍后重试",
      focusTarget: "audioDlRetry",
    };
  }
  if (status === 502) {
    return {
      message: detail || "上游音频下载失败，可重试下载或重新提取",
      focusTarget: "audioDlRetry",
    };
  }
  if (status === 504) {
    return {
      message: detail || "准备音频超时，请重试下载或重新提取",
      focusTarget: "audioDlRetry",
    };
  }
  return {
    message: detail || `音频下载失败（HTTP ${status}）`,
    focusTarget: "audioDlRetry",
  };
}

async function startAudioDownload() {
  if (!currentAudioJob || activeAudioDownload) return;
  const job = currentAudioJob;
  const dl = $("audioDl");
  const statusEl = $("audioDlStatus");
  const errBox = $("audioDlErrorBox");
  const errEl = $("audioDlError");
  const controller = new AbortController();
  activeAudioDownload = controller;
  if (document.activeElement === $("audioDlRetry")) dl.focus();
  dl.setAttribute("aria-busy", "true");
  dl.setAttribute("aria-disabled", "true");
  dl.textContent = "正在准备音频…";
  errBox.classList.remove("visible");
  $("audioDlErrorActions").hidden = true;
  errEl.textContent = "";
  setLiveText(statusEl, "正在获取音频文件…");
  try {
    const r = await fetch("/api/audio/download/prepare", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ job }),
      signal: controller.signal,
    });
    let data = null;
    try {
      data = await r.json();
    } catch {
      data = null;
    }
    if (activeAudioDownload !== controller) return;
    if (!r.ok || !data || !data.ok) {
      const detail = data && (data.detail || data.error);
      const errInfo = formatAudioPrepareError(r.status, detail);
      showAudioDownloadError(errInfo.message, errInfo.focusTarget);
      return;
    }
    triggerAttachmentDownload(
      data.download_url || `/api/audio/download?job=${encodeURIComponent(job)}`,
      data.filename || `audio.${currentAudioExt}`,
    );
    setLiveText(statusEl, `已开始下载：${data.filename || "audio"}（${fmtSize(data.filesize)}）`);
  } catch (err) {
    if (activeAudioDownload === controller) {
      showAudioDownloadError("音频下载请求失败：" + err, "audioDlRetry");
    }
  } finally {
    if (activeAudioDownload === controller) {
      activeAudioDownload = null;
      dl.removeAttribute("aria-busy");
      dl.removeAttribute("aria-disabled");
      dl.textContent = "下载音频";
    }
  }
}

$("audioDl").onclick = () => {
  startAudioDownload();
};

$("audioDlRetry").onclick = () => {
  startAudioDownload();
};

$("audioDlReparse").onclick = () => {
  if (!$("url").value.trim()) {
    $("url").focus();
    return;
  }
  $("parseAudio").focus();
  parseMedia("audio");
};

async function parseMedia(mode) {
  if (isParsing) return;
  const images = mode === "image";
  const audioMode = mode === "audio";
  const url = $("url").value.trim();
  const result = $("result");
  const parseBtn = $(images ? "parseImages" : (audioMode ? "parseAudio" : "parse"));
  clearImage();
  gallery = [];
  $("gallery").hidden = true;
  resetAudioResult();
  result.hidden = true;
  lastDirectUrl = "";
  currentJob = "";
  $("copyDirect").hidden = true;
  resetPreview();
  resetDownloadFeedback();
  if (!url) {
    $("url").setAttribute("aria-invalid", "true");
    $("url").setAttribute("aria-describedby", "statusError");
    announceStatus("error", "请先粘贴链接或分享口令");
    $("url").focus();
    return;
  }
  clearUrlError();
  const t0 = performance.now();
  isParsing = true;
  $("parse").setAttribute("aria-disabled", "true");
  $("parseAudio").setAttribute("aria-disabled", "true");
  $("parseImages").setAttribute("aria-disabled", "true");
  parseBtn.setAttribute("aria-busy", "true");
  announceStatus("progress", images ? "正在查找公开图片…" : (audioMode ? "正在提取音频…" : "正在并行解析…"));
  try {
    const file = $("cookiesFile").files && $("cookiesFile").files[0];
    const browser = $("cookiesBrowser").value;
    const audioFormat = $("audioFormat").value || "original";
    const endpoint = images ? "/api/images" : (audioMode ? "/api/audio" : "/api/parse");
    let r;
    if (!images && (file || browser)) {
      const fd = new FormData();
      fd.append("url", url);
      if (audioMode) fd.append("format", audioFormat);
      if (browser) fd.append("cookies_from_browser", browser);
      if (file) fd.append("cookies_file", file, file.name);
      r = await fetch(endpoint, { method: "POST", body: fd });
    } else {
      const payload = audioMode ? { url, format: audioFormat } : { url };
      r = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
    }
    let data;
    try {
      data = await r.json();
    } catch {
      announceStatus("error", `服务响应异常（HTTP ${r.status}）`);
      return;
    }
    const elapsed = ((performance.now() - t0) / 1000).toFixed(1);
    if (!data.ok) {
      let msg = data.error || "解析失败";
      if (data.needs_cookie && data.hint) msg += " — " + data.hint;
      else if (data.needs_cookie) msg += " — 可展开上方「本机 Cookies」上传 Netscape 文件";
      announceStatus("error", `${msg}（${elapsed}s）`);
      return;
    }
    if (images) {
      gallery = data.images;
      const source = { direct: "图片直链", gallery: "图集", article: "正文图片", metadata: "页面分享图，可能仅为封面" };
      $("galleryTitle").textContent = source[data.source] || "图片";
      $("imageStatus").textContent = "";
      $("gallery").hidden = false;
      $("imagePrev").hidden = $("imageNext").hidden = gallery.length < 2;
      $("galleryTitle").focus();
      announceStatus("ok", `找到 ${gallery.length} 张候选图片（${elapsed}s）`);
      showImage(0, { deferStatus: true });
      return;
    }
    if (audioMode) {
      currentAudioJob = data.job || "";
      currentAudioDirectUrl = data.direct_url || "";
      currentAudioExt = data.ext || "m4a";
      $("audioPlatform").textContent = data.platform || "未知平台";
      $("audioEngine").textContent = data.extractor || "";
      $("audioTitle").textContent = data.title || "未命名音频";
      const trackLabel = data.audio_only ? "纯音频流" : "需从视频轨剥离";
      $("audioInfo").textContent = `${currentAudioExt.toUpperCase()} · ${trackLabel} · ${fmtSize(data.filesize)}`;
      if (currentAudioDirectUrl) $("audioCopyDirect").hidden = false;
      const aPreview = $("audioPreview");
      const aHint = $("audioPreviewHint");
      aPreview.setAttribute("aria-label", data.title ? `音频预览：${data.title}` : "音频预览");
      aPreview.onerror = () => {
        const audioResult = $("audioResult");
        const active = document.activeElement;
        const shouldMoveFocus =
          !audioResult.hidden &&
          (active === aPreview || (active && aPreview.contains(active)));
        aPreview.hidden = true;
        setLiveText(aHint, "当前音频地址无法在线预览，可尝试直接下载");
        if (shouldMoveFocus) {
          const dl = $("audioDl");
          if (dl && !dl.hidden) {
            dl.focus();
          } else {
            $("audioTitle").focus();
          }
        }
      };
      if (data.preview_url) {
        aPreview.src = data.preview_url;
        aPreview.hidden = false;
        aHint.textContent = data.hint || "";
      } else {
        aPreview.hidden = true;
        aHint.textContent = data.hint || "当前音频不支持在线预览，可直接点击下载";
      }
      $("audioResult").hidden = false;
      $("audioTitle").focus();
      announceStatus("ok", data.hint ? `${data.hint}（${elapsed}s）` : `已提取音频信息（${elapsed}s）`);
      return;
    }
    const verificationText = data.media_verification === "header"
      ? "已取得视频地址并读取媒体头；完整内容以下载结果为准"
      : data.media_verification === "manifest"
        ? "已取得播放清单，下载时需处理分片"
        : "已取得格式信息，尚未验证完整下载";
    announceStatus("ok", `${verificationText}（${elapsed}s）`);
    const titleText = data.title || "未命名";
    $("title").textContent = titleText;
    $("platform").textContent = data.platform || "未知平台";
    $("engine").textContent = data.extractor || "";
    $("info").textContent = `${(data.ext || "mp4").toUpperCase()} · ${fmtSize(data.filesize)}`;
    currentJob = data.job || "";
    if (data.direct_url) {
      lastDirectUrl = data.direct_url;
      $("copyDirect").hidden = false;
    }
    const preview = $("preview");
    const hint = $("previewHint");
    const toggle = $("togglePreview");
    preview.setAttribute("aria-label", data.title ? `视频预览：${data.title}` : "视频预览");
    hint.textContent = "";
    currentThumbnail = data.thumbnail || "";
    preview.onerror = () => {
      const active = document.activeElement;
      const shouldMoveFocus =
        !result.hidden &&
        (active === toggle || active === preview || (active && preview.contains(active)));
      preview.hidden = true;
      toggle.hidden = true;
      if (currentThumbnail) {
        $("thumb").src = currentThumbnail;
        $("thumb").hidden = false;
      }
      setLiveText(hint, "当前候选地址无法预览，可尝试下载；下载是否成功以实际结果为准");
      if (shouldMoveFocus) {
        const dl = $("dl");
        if (dl && !dl.hidden) {
          dl.focus();
        } else {
          $("title").focus();
        }
      }
    };
    if (currentThumbnail) {
      preview.poster = currentThumbnail;
      $("thumb").src = currentThumbnail;
      $("thumb").hidden = true;
    } else {
      preview.removeAttribute("poster");
      $("thumb").hidden = true;
    }
    let pendingPreviewHint = "";
    if (!data.preview_url || data.preview_available !== true) {
      preview.onerror = null;
      preview.pause();
      preview.removeAttribute("src");
      preview.load();
      preview.hidden = true;
      toggle.hidden = true;
      if (currentThumbnail) $("thumb").hidden = false;
      pendingPreviewHint =
        (data.media_warning || "当前格式没有可用的单文件预览") + "；下载时会重新提取或合并媒体。";
    } else {
      preview.src = data.preview_url;
      preview.hidden = false;
      toggle.hidden = false;
      toggle.setAttribute("aria-expanded", "true");
      toggle.textContent = "收起预览";
    }
    hint.textContent = "";
    result.hidden = false;
    $("title").focus();
    if (pendingPreviewHint) {
      const seq = ++previewHintSeq;
      requestAnimationFrame(() => {
        if (seq !== previewHintSeq || result.hidden) return;
        setLiveText(hint, pendingPreviewHint);
      });
    }
  } catch (err) {
    announceStatus("error", "网络错误：" + err);
  } finally {
    isParsing = false;
    $("parse").removeAttribute("aria-disabled");
    $("parseAudio").removeAttribute("aria-disabled");
    $("parseImages").removeAttribute("aria-disabled");
    parseBtn.removeAttribute("aria-busy");
  }
}

loadHealth();

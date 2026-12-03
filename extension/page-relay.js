// Content script (all frames, isolated world): forwards what page-sniffer.js saw to the extension, and
// reads the page itself for stream links: <video>/<source>/<track> tags, og:video and similar meta tags,
// JSON-LD VideoObject, and media URLs written inside the page's HTML / inline scripts.
(() => {
  if (window.__ytdlRelay) return;
  window.__ytdlRelay = true;

  const SEGMENT = /\.(ts|m4s|aac|m4f|cmfv|cmfa)(?:$|[?#])|[?&](bytestart|range)=|\/(seg|segment|frag|chunk)[-_/]?\d/i;
  const FOUND = /https?:(?:\\?\/){2}[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|m4v|webm|mp3|m4a|vtt|srt)(?:\?[^\s"'<>\\]*)?/gi;
  const classify = (url) => {
    if (/\.m3u8(?:$|[/?#&])|[?&]format=m3u8/i.test(url)) return "hls";
    if (/\.mpd(?:$|[/?#&])/i.test(url)) return "dash";
    if (/\.(vtt|srt|ttml|dfxp|ass|ssa|sbv)(?:$|[?#])/i.test(url)) return "sub";
    if (/\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|ogg|opus|flac|wav)(?:$|[?#])/i.test(url) && !SEGMENT.test(url)) return "file";
    return null;
  };
  const abs = (u) => { try { const a = new URL(u, location.href); return /^https?:$/.test(a.protocol) ? a.href : null; } catch { return null; } };
  const clean = (s) => s.replace(/\\\//g, "/").replace(/\\u0026/gi, "&").replace(/\\u002F/gi, "/").replace(/&amp;/g, "&");

  let queue = [], timer = null;
  const known = new Map(); // everything reported so far, so it can be sent again if the extension forgot it
  const send = (entry) => {
    const key = entry.kind + entry.url;
    if (known.has(key) || known.size > 300) return;
    const e = { ...entry, frame: location.href };
    known.set(key, e);
    queue.push(e);
    timer ??= setTimeout(flush, 300);
  };
  function flush() {
    timer = null;
    const entries = queue;
    queue = [];
    if (!entries.length) return;
    try { chrome.runtime.sendMessage({ type: "media-note", entries }, () => void chrome.runtime.lastError); } catch {}
  }

  window.addEventListener("message", (e) => {
    if (e.source !== window || e.data?.source !== "ytdl-media" || !e.data.entry) return;
    const { url, kind, via, mime, body, info, size } = e.data.entry;
    if (typeof url === "string" && typeof kind === "string") send({ url, kind, via, mime, info, size: Number(size) || 0, body: typeof body === "string" ? body : undefined });
  });

  const note = (u, via) => {
    const url = u && abs(u);
    const kind = url && classify(url);
    if (kind) send({ url, kind, via });
  };

  function scan() {
    for (const el of document.querySelectorAll("video, audio, source")) {
      note(el.currentSrc || el.getAttribute("src"), "dom");
    }
    for (const t of document.querySelectorAll("track[src]")) {
      const url = abs(t.getAttribute("src"));
      if (url) send({ url, kind: "sub", via: "dom", lang: t.srclang || "", label: t.label || "" });
    }
    for (const m of document.querySelectorAll(
      'meta[property^="og:video"], meta[property^="og:audio"], meta[name="twitter:player:stream"], meta[itemprop="contentUrl"]')) note(m.content, "meta");
    for (const l of document.querySelectorAll('link[rel="alternate"][type*="mpegurl" i], link[rel="alternate"][type*="dash" i]')) note(l.href, "meta");
    for (const s of document.querySelectorAll('script[type="application/ld+json"]')) {
      for (const m of (s.textContent || "").matchAll(/"(?:contentUrl|embedUrl)"\s*:\s*"([^"]+)"/g)) note(clean(m[1]), "ldjson");
    }
    // Links written into inline scripts / the markup (players configured by an inline JSON blob).
    let html = "";
    try { html = document.documentElement.innerHTML; } catch {}
    if (html.length > 6_000_000) html = html.slice(0, 6_000_000);
    let n = 0;
    for (const m of html.matchAll(FOUND)) {
      note(clean(m[0]), "html");
      if (++n >= 40) break;
    }
  }

  let scanTimer = null;
  const later = (ms) => { clearTimeout(scanTimer); scanTimer = setTimeout(scan, ms); };
  later(800);
  setTimeout(scan, 4000);
  try {
    new MutationObserver((muts) => {
      if (muts.some((m) => [...m.addedNodes].some((n) => n.nodeType === 1 && /^(VIDEO|AUDIO|SOURCE|TRACK|IFRAME)$/.test(n.tagName)))) later(500);
    }).observe(document.documentElement, { childList: true, subtree: true });
  } catch {}
  // A fresh scan when the user opens the dialog (content.js asks).
  chrome.runtime.onMessage.addListener((msg) => {
    if (msg?.type !== "rescan") return;
    scan();
    // Re-send what was found earlier: the extension drops a tab's list on navigation.
    queue = [...known.values()];
    clearTimeout(timer);
    timer = setTimeout(flush, 50);
  });
})();

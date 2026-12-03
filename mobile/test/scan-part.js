
// ---- DOM / page-text scan (adapted from the extension's page-relay.js)
(() => {
  if (window.__ytdlScan) return;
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
  const sent = new Set();
  const send = (entry) => {
    const key = entry.kind + entry.url;
    if (sent.has(key) || sent.size > 300) return;
    sent.add(key);
    try { window.YTDL && YTDL.report(JSON.stringify(entry)); } catch (e) {}
  };
  const note = (u, via) => { const url = u && abs(u); const kind = url && classify(url); if (kind) send({ url, kind, via }); };
  function scan() {
    for (const el of document.querySelectorAll("video, audio, source")) note(el.currentSrc || el.getAttribute("src"), "dom");
    for (const t of document.querySelectorAll("track[src]")) { const url = abs(t.getAttribute("src")); if (url) send({ url, kind: "sub", via: "dom" }); }
    for (const m of document.querySelectorAll('meta[property^="og:video"], meta[property^="og:audio"], meta[name="twitter:player:stream"], meta[itemprop="contentUrl"]')) note(m.content, "meta");
    for (const s of document.querySelectorAll('script[type="application/ld+json"]')) {
      for (const m of (s.textContent || "").matchAll(/"(?:contentUrl|embedUrl)"\s*:\s*"([^"]+)"/g)) note(clean(m[1]), "ldjson");
    }
    let html = "";
    try { html = document.documentElement.innerHTML; } catch (e) {}
    if (html.length > 6000000) html = html.slice(0, 6000000);
    let n = 0;
    for (const m of html.matchAll(FOUND)) { note(clean(m[0]), "html"); if (++n >= 40) break; }
  }
  window.__ytdlScan = scan;
  setTimeout(scan, 800);
  setTimeout(scan, 4000);
})();

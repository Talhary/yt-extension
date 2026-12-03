// Generated for the mobile app from extension/page-sniffer.js (reports through the YTDL JavaScript bridge).
// Runs inside every page (world: MAIN, all frames) so it can see what the page's own scripts load.
// The network log (background.js) misses a lot: API replies that carry the video link, manifests fetched
// by players through fetch/XHR, MediaSource players. This wraps fetch/XHR, reads the replies that look
// like they could hold stream links, and reports them to page-relay.js, which forwards them to the extension.
(() => {
  if (window.__ytdlSniffer) return;
  window.__ytdlSniffer = true;

  const SEGMENT = /\.(ts|m4s|aac|m4f|cmfv|cmfa)(?:$|[?#])|[?&](bytestart|range)=|\/(seg|segment|frag|chunk)[-_/]?\d/i;
  const FOUND = /https?:(?:\\?\/){2}[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|m4v|webm|mp3|m4a|vtt|srt)(?:\?[^\s"'<>\\]*)?/gi;
  const seen = new Set();
  const MAX_MANIFEST = 600_000; // playlists / manifests are passed along as text: some links only work once

  const classify = (url) => {
    if (/\.m3u8(?:$|[/?#&])|[?&]format=m3u8/i.test(url)) return "hls";
    if (/\.mpd(?:$|[/?#&])/i.test(url)) return "dash";
    if (/\.(vtt|srt|ttml|dfxp|ass|ssa|sbv)(?:$|[?#])/i.test(url)) return "sub";
    if (/\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|ogg|opus|flac|wav)(?:$|[?#])/i.test(url) && !SEGMENT.test(url)) return "file";
    return null;
  };

  const report = (entry) => {
    const key = entry.kind + entry.url;
    if (seen.has(key) || seen.size > 400) return;
    seen.add(key);
    try { window.YTDL && YTDL.report(JSON.stringify(entry)); } catch (e) {}
  };

  // What are these bytes? MP4 (ftyp/styp/moof...), WebM, MPEG-TS, or one of those behind junk (a fake image header).
  const BOXES = new Set(["ftyp", "styp", "moof", "moov", "sidx", "mdat", "free", "skip"]);
  const four = (d, i) => String.fromCharCode(d[i], d[i + 1], d[i + 2], d[i + 3]);
  function mediaKind(d) {
    if (!d || d.length < 16) return null;
    if (BOXES.has(four(d, 4))) return "mp4";
    if (d[0] === 0x1a && d[1] === 0x45 && d[2] === 0xdf && d[3] === 0xa3) return "webm";
    if (d[0] === 0x47 && d[188] === 0x47) return "ts";
    const lim = Math.min(d.length - 16, 65536);
    for (let i = 4; i < lim; i++) {
      if ((d[i] === 0x66 || d[i] === 0x73 || d[i] === 0x6d) && ["ftyp", "styp", "moof"].includes(four(d, i))) return "mp4-after-junk";
      if (d[i] === 0x47 && d[i + 188] === 0x47 && d[i + 376] === 0x47) return "ts-after-junk";
    }
    return null;
  }
  let binReports = 0;
  // Binary reply that is really media, whatever its address / content type says.
  function reportBin(url, bytes, res, extra) {
    const k = mediaKind(bytes);
    if (!k || binReports >= 24) return;
    binReports++;
    const len = Number(res.length || 0);
    report({ url, kind: "bin", via: "sniff", info: `${k} ${res.status} ct=${(res.type || "").split(";")[0]} len=${len || "?"}${extra || ""}` });
    // a big whole-file reply is a video file in its own right
    if ((k === "mp4" || k === "webm") && len > 3_000_000 && !classify(url)) report({ url, kind: "file", via: "sniff", size: len });
  }
  const SKIP_TYPE = /^(text|font)\/|json|javascript|xml|html|css|svg|wasm|mpegurl/i;

  const absolute = (u, base) => { try { return new URL(u, base || location.href).href; } catch { return null; } };
  const clean = (s) => s.replace(/\\\//g, "/").replace(/\\u0026/gi, "&").replace(/\\u002F/gi, "/").replace(/&amp;/g, "&");

  // Text of a reply: is it a manifest itself, or does it mention stream links?
  function inspect(text, url) {
    if (!text) return;
    const head = text.slice(0, 64).trimStart();
    if (head.startsWith("#EXTM3U")) return report({ url, kind: "hls", via: "body", body: text.slice(0, MAX_MANIFEST) });
    if (head.startsWith("WEBVTT")) return report({ url, kind: "sub", via: "body" });
    if (/^<\?xml|^<MPD/.test(head) && /<MPD[\s>]/.test(text.slice(0, 2000))) return report({ url, kind: "dash", via: "body", body: text.slice(0, MAX_MANIFEST) });
    if (!/^[{[<(]/.test(head) && !/^[\w$.]+\s*[=(]/.test(head)) return;
    let n = 0;
    for (const m of text.matchAll(FOUND)) {
      const u = absolute(clean(m[0]), url);
      const kind = u && classify(u);
      if (kind) report({ url: u, kind, via: "scan" });
      if (++n >= 25) break;
    }
  }

  const TEXTISH = /json|text|xml|javascript|mpegurl|octet-stream|^$/i;
  const MAX_BODY = 3_000_000;

  const origFetch = window.fetch;
  window.fetch = async function (...args) {
    const res = await origFetch.apply(this, args);
    try {
      const url = res.url || absolute(typeof args[0] === "string" ? args[0] : args[0]?.url);
      const kind = url && classify(url);
      const type = res.headers.get("content-type") || "";
      const len = Number(res.headers.get("content-length") || 0);
      if ((kind === "hls" || kind === "dash") && !res.ok) report({ url, kind: "fail", via: "fetch", info: `${kind} fetch ${res.status}` });
      if (!kind && res.ok && res.body && !SKIP_TYPE.test(type) && (!len || len > 20000)) {
        const rng = (() => { try { return new Headers(args[1]?.headers || args[0]?.headers).get("range") || ""; } catch { return ""; } })();
        const r2 = res.clone().body.getReader();
        r2.read().then(({ value }) => { r2.cancel().catch(() => {}); reportBin(url, value, { status: res.status, type, length: len || Number((res.headers.get("content-range") || "").split("/")[1]) }, rng ? ` range=${rng}` : ""); }, () => {});
      }
      if (kind === "hls" || kind === "dash") {
        if (res.ok) {
          const info = (b) => `fetch ${res.status} body=${b == null ? "none" : b.length}`;
          if (!len || len < MAX_MANIFEST) res.clone().text().then((t) => report({ url, kind, via: "fetch", body: t.slice(0, MAX_MANIFEST), info: info(t) }), () => report({ url, kind, via: "fetch", info: info() }));
          else report({ url, kind, via: "fetch", info: info() });
        }
      } else if (kind && kind !== "file") report({ url, kind, via: "fetch" });
      if (url && !kind && TEXTISH.test(type) && (!len || len < MAX_BODY)) res.clone().text().then((t) => inspect(t, url), () => {});
    } catch {}
    return res;
  };

  const xOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (...a) {
    this.addEventListener("load", () => {
      try {
        const url = this.responseURL || absolute(String(a[1]));
        const kind = url && classify(url);
        if ((kind === "hls" || kind === "dash") && this.status < 400) { // an error reply is a dead mirror, not a stream
          const rt = this.responseType, status = this.status;
          const done = (body) => report({ url, kind, via: "xhr", body: body?.slice(0, MAX_MANIFEST), info: `xhr ${status} type=${rt || "text"} body=${body == null ? "none" : body.length}` });
          if (rt === "" || rt === "text") done(this.responseText);
          else if (rt === "arraybuffer") done(this.response?.byteLength < MAX_MANIFEST ? new TextDecoder().decode(this.response) : undefined);
          else if (rt === "blob") (this.response?.size < MAX_MANIFEST ? this.response.text() : Promise.resolve(undefined)).then(done, () => done());
          else done();
        } else if ((kind === "hls" || kind === "dash")) report({ url, kind: "fail", via: "xhr", info: `${kind} xhr ${this.status}` });
        else if (kind && kind !== "file") report({ url, kind, via: "xhr" });
        else if (!kind && this.status < 400 && (this.responseType === "arraybuffer" || this.responseType === "blob")) {
          const ct = this.getResponseHeader("content-type") || "";
          if (!SKIP_TYPE.test(ct)) {
            const size = this.responseType === "blob" ? this.response?.size : this.response?.byteLength;
            const view = this.responseType === "blob" ? this.response.slice(0, 65536).arrayBuffer() : Promise.resolve(this.response.slice(0, 65536));
            if (size > 20000) view.then((b) => reportBin(url, new Uint8Array(b), { status: this.status, type: ct, length: size }, " xhr"), () => {});
          }
        }
        if (!kind && (this.responseType === "" || this.responseType === "text") && TEXTISH.test(this.getResponseHeader("content-type") || "")) {
          inspect(this.responseText?.slice(0, MAX_BODY), url);
        }
      } catch {}
    });
    return xOpen.apply(this, a);
  };

  // MediaSource players stream into a blob: URL, so the element itself has no link. Note that it happened,
  // so the extension can say why nothing was found rather than just "no video".
  try {
    const addSB = MediaSource.prototype.addSourceBuffer;
    MediaSource.prototype.addSourceBuffer = function (mime) {
      report({ url: `mse:${location.href}`, kind: "mse", via: "mse", mime });
      return addSB.call(this, mime);
    };
  } catch {}

  // Players that set src from script.
  try {
    const d = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, "src");
    Object.defineProperty(HTMLMediaElement.prototype, "src", {
      ...d,
      set(v) {
        try {
          const u = absolute(String(v)), k = u && /^https?:/.test(u) && classify(u);
          if (k) report({ url: u, kind: k, via: "element" });
        } catch {}
        return d.set.call(this, v);
      },
    });
  } catch {}
})();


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

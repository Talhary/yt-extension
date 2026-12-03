// Service worker. The downloading itself happens in the engine (offscreen.html + engine/), which lives as
// long as it is working; this worker routes messages to it and does what only it can:
//   - cookies: reads the user's login for YouTube and hands it to the engine (option "Use my login")
//   - header rules: requests the engine marks with ytpc=<client> get the User-Agent / Origin / Cookie the
//     YouTube clients need (fetch() can't set those headers itself)
//   - files: saves finished files with chrome.downloads, and "show in folder"
//   - media sniffing: remembers the video/audio/HLS URLs each tab loads, for sites other than YouTube
import { CLIENTS } from "./engine/ytp.js";

const ORIGIN = "https://www.youtube.com";

// ---------------------------------------------------------------- engine

let creating = null;
let markReady = null;
let engineReady = null;

async function ensureEngine() {
  if (await chrome.offscreen.hasDocument()) {
    if (!engineReady) engineReady = Promise.resolve(); // worker restarted while the engine kept running
    return engineReady;
  }
  engineReady = new Promise((r) => { markReady = r; });
  creating ??= chrome.offscreen.createDocument({
    url: "offscreen.html",
    reasons: ["BLOBS", "WORKERS", "IFRAME_SCRIPTING"],
    justification: "Downloads, merges and converts videos the user asked to save.",
  }).finally(() => { creating = null; });
  await creating;
  await Promise.race([engineReady, new Promise((r) => setTimeout(r, 10000))]);
}

async function toEngine(type, payload) {
  await ensureEngine();
  for (let attempt = 0; ; attempt++) {
    try {
      const res = await chrome.runtime.sendMessage({ target: "engine", type, payload });
      return res ?? { ok: false, error: "The download engine did not answer" };
    } catch (e) {
      if (attempt >= 3) return { ok: false, error: String(e.message || e) };
      await new Promise((r) => setTimeout(r, 300)); // engine still loading
    }
  }
}

// ---------------------------------------------------------------- header rules

const CLIENT_RULES = Object.entries({ ...CLIENTS, web: { ua: null } }).map(([name, c], i) => ({
  id: 1 + i, priority: 1,
  // Also tab requests: the ad-free player (player.js) streams from the YouTube page itself.
  condition: { regexFilter: `[?&]ytpc=${name}(&|$)`, resourceTypes: ["xmlhttprequest", "other", "media"] },
  action: {
    type: "modifyHeaders",
    requestHeaders: [
      ...(c.ua ? [{ header: "user-agent", operation: "set", value: c.ua }] : []),
      { header: "origin", operation: "set", value: ORIGIN },
    ],
  },
}));
const COOKIE_RULE = 20;   // Cookie for the logged-in clients' API calls
const REFERER_RULE = 30;  // Referer/Origin for media fetched from other sites

async function setupRules() {
  const old = (await chrome.declarativeNetRequest.getSessionRules()).map((r) => r.id);
  await chrome.declarativeNetRequest.updateSessionRules({ removeRuleIds: old, addRules: CLIENT_RULES });
}
setupRules();

let lastCookie = null;
async function setCookieRule(cookie) {
  if (cookie === lastCookie) return;
  lastCookie = cookie;
  await chrome.declarativeNetRequest.updateSessionRules({
    removeRuleIds: [COOKIE_RULE],
    addRules: cookie ? [{
      id: COOKIE_RULE, priority: 2,
      condition: { regexFilter: "^https://www\\.youtube\\.com/youtubei/v1/[a-z]+\\?.*[?&]ytpc=(tv|mweb|web)(&|$)",
        tabIds: [-1], resourceTypes: ["xmlhttprequest", "other"] },
      action: { type: "modifyHeaders", requestHeaders: [{ header: "cookie", operation: "set", value: cookie }] },
    }] : [],
  });
}

// Media on other sites often only loads the way the page loaded it: same Referer/Origin, same cookies.
// Fallback for any host: the tab's page as referrer.
async function setRefererRule(pageUrl) {
  let origin;
  try { origin = new URL(pageUrl).origin; } catch { return; }
  await chrome.declarativeNetRequest.updateSessionRules({
    removeRuleIds: [REFERER_RULE],
    addRules: [{
      id: REFERER_RULE, priority: 1,
      condition: { tabIds: [-1], excludedRequestDomains: ["youtube.com", "googlevideo.com", "ytimg.com"],
        resourceTypes: ["xmlhttprequest", "other", "media"] },
      action: { type: "modifyHeaders", requestHeaders: [
        { header: "referer", operation: "set", value: pageUrl },
        { header: "origin", operation: "set", value: origin },
      ] },
    }],
  });
}

// For each host the tab streamed from: the Referer/Origin the page really sent to it (frames included),
// and the cookies the browser holds for it. Applies to the engine's and the downloads' requests only (tabId -1).
const HOST_RULES = 100, MAX_HOST_RULES = 24;
async function setMediaRules(pageUrl, media = []) {
  await setRefererRule(pageUrl);
  const byHost = new Map();
  for (const m of media) {
    if (!/^https?:/.test(m.url)) continue;
    const host = new URL(m.url).hostname;
    const cur = byHost.get(host);
    if (!cur || (!cur.referer && m.referer)) byHost.set(host, { url: m.url, referer: m.referer || cur?.referer || m.frame || "" });
  }
  const rules = [];
  let id = HOST_RULES;
  for (const [host, m] of [...byHost].slice(0, MAX_HOST_RULES)) {
    const referer = m.referer || pageUrl;
    let origin;
    try { origin = new URL(referer).origin; } catch { origin = ""; }
    const headers = [{ header: "referer", operation: "set", value: referer }];
    if (origin) headers.push({ header: "origin", operation: "set", value: origin });
    try {
      const jar = (await chrome.cookies.getAll({ url: m.url })).filter((c) => !c.partitionKey);
      if (jar.length) headers.push({ header: "cookie", operation: "set", value: jar.map((c) => `${c.name}=${c.value}`).join("; ") });
    } catch {}
    rules.push({ id: id++, priority: 2, condition: { tabIds: [-1], requestDomains: [host], resourceTypes: ["xmlhttprequest", "other", "media"] },
      action: { type: "modifyHeaders", requestHeaders: headers } });
  }
  const old = Array.from({ length: MAX_HOST_RULES }, (_, k) => HOST_RULES + k);
  await chrome.declarativeNetRequest.updateSessionRules({ removeRuleIds: old, addRules: rules });
}

// The user's YouTube login as a Cookie header ("" if off or signed out).
async function youtubeCookie() {
  const { useCookies } = await chrome.storage.sync.get({ useCookies: true });
  if (!useCookies) return "";
  const cookies = await chrome.cookies.getAll({ domain: "youtube.com" });
  if (!cookies.some((c) => c.name === "SAPISID" || c.name === "__Secure-3PAPISID")) return "";
  return cookies.filter((c) => !c.partitionKey).map((c) => `${c.name}=${c.value}`).join("; ");
}

// ---------------------------------------------------------------- media sniffing (other sites)

const HLS = /mpegurl/i, DASH = /dash\+xml/i;
const SEGMENT = /\.(ts|m4s|aac|m4f|cmfv|cmfa)(?:$|[?#])|[?&](bytestart|range)=|\/(seg|segment|frag|chunk)[-_/]?\d/i;
const mediaKey = (tabId) => `media:${tabId}`;

// One writer at a time: several listeners add to the same tab's list, and read-modify-write would drop entries.
let mediaChain = Promise.resolve();
function addMedia(tabId, entries) {
  const key = mediaKey(tabId);
  mediaChain = mediaChain.then(async () => {
    const list = (await chrome.storage.session.get({ [key]: [] }))[key];
    for (const e of entries) {
      const i = list.findIndex((m) => m.url === e.url && m.kind === e.kind);
      if (i >= 0) { list[i] = { ...list[i], ...e, via: list[i].via === "net" ? "net" : e.via, time: list[i].time, referer: list[i].referer || e.referer || "" }; }
      else list.push(e);
    }
    // "bin" / "fail" entries are only for the debug report: keep the newest 40 so they can't push real streams out.
    const notes = list.filter((m) => m.kind === "bin" || m.kind === "fail");
    const drop = new Set(notes.slice(0, Math.max(0, notes.length - 40)));
    await chrome.storage.session.set({ [key]: list.filter((m) => !drop.has(m)).slice(-120) });
  }).catch(() => {});
}

// The Referer/Origin the page sent with each request, so the same ones can be used to fetch it again.
const sentHeaders = new Map();
// Requests a page's service worker makes carry no tab (tabId -1), but do name the page's origin as initiator.
// Our own engine's requests are initiated by chrome-extension://, so they never match this.
const fromPageWorker = (d) => d.tabId < 0 && /^https?:/.test(d.initiator || "");
async function owningTab(d) {
  if (d.tabId >= 0) return d.tabId;
  if (!fromPageWorker(d)) return -1;
  const tabs = await chrome.tabs.query({});
  const own = tabs.find((t) => { try { return new URL(t.url).origin === d.initiator; } catch { return false; } });
  if (own) return own.id;
  const [active] = await chrome.tabs.query({ active: true, lastFocusedWindow: true }); // worker of an embedded frame
  return active?.id ?? -1;
}
async function addMediaFor(d, entries) {
  const id = await owningTab(d);
  if (id < 0) return;
  addMedia(id, d.tabId < 0 ? entries.map((e) => ({ ...e, info: `${e.info ? e.info + " " : ""}(service worker)` })) : entries);
}

chrome.webRequest.onBeforeSendHeaders.addListener((d) => {
  if (d.tabId < 0 && !fromPageWorker(d)) return;
  const h = (n) => d.requestHeaders?.find((x) => x.name.toLowerCase() === n)?.value || "";
  if (sentHeaders.size > 400) sentHeaders.delete(sentHeaders.keys().next().value);
  sentHeaders.set(d.requestId, { referer: h("referer"), origin: h("origin") });
}, { urls: ["http://*/*", "https://*/*"], types: ["media", "xmlhttprequest", "other"] }, ["requestHeaders", "extraHeaders"]);

// Playlist / manifest text the page itself received. Some CDNs answer a second request for the same
// link with 404, so the engine reads the page's copy instead of fetching it again.
const bodyKey = (tabId) => `mbody:${tabId}`;
function addBody(tabId, url, text) {
  const key = bodyKey(tabId);
  mediaChain = mediaChain.then(async () => {
    const cur = (await chrome.storage.session.get({ [key]: [] }))[key].filter(([u]) => u !== url);
    cur.push([url, text]);
    const keep = [];
    let total = 0;
    for (const e of cur.reverse()) { total += e[1].length; if (total > 4_000_000 || keep.length >= 16) break; keep.push(e); }
    await chrome.storage.session.set({ [key]: keep.reverse() });
  }).catch(() => {});
}

const SUB_TYPE = /text\/vtt|x-subrip|ttml\+xml|x-ssa|dfxp/i;

chrome.webRequest.onHeadersReceived.addListener((d) => {
  if ((d.tabId < 0 && !fromPageWorker(d)) || d.statusCode >= 300 /* errors and redirect hops: only the final reply is a stream */ || /(^|\.)(youtube\.com|googlevideo\.com)$/.test(new URL(d.url).hostname)) return;
  const header = (n) => d.responseHeaders?.find((h) => h.name.toLowerCase() === n)?.value || "";
  const type = header("content-type");
  const path = new URL(d.url).pathname;
  let kind = null;
  if (HLS.test(type) || /\.m3u8(?:$|[/?#&])|[?&]format=m3u8/i.test(d.url)) kind = "hls";
  else if (DASH.test(type) || /\.mpd(?:$|[/?#&])/i.test(d.url)) kind = "dash";
  else if (SUB_TYPE.test(type) || /\.(vtt|srt|ttml|dfxp|ass|ssa|sbv)$/i.test(path)) kind = "sub";
  else if (/^(video|audio)\//i.test(type) && !/mp2t|mpegts/i.test(type) && !SEGMENT.test(d.url)) kind = "file";
  else if (/octet-stream|binary/i.test(type) && /\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|ogg|opus|flac)$/i.test(path) && !SEGMENT.test(d.url)) kind = "file";
  const size = Number(header("content-range").split("/")[1] || header("content-length")) || 0;
  if (!kind) {
    // Not recognisable as media: note big binary replies for the debug report (a site hiding video as ".png"...).
    if (!/^(text|font)\/|json|javascript|xml|html|css|svg|wasm|mpegurl/i.test(type) && (size === 0 || size >= 30000) && !/\.(js|css|woff2?|ico|svg|json)(?:$|[?#])/i.test(path)) {
      addMediaFor(d, [{ url: d.url, kind: "bin", size, time: Date.now(), via: "net", info: `ct=${type.split(";")[0] || "?"} ${d.type} ${d.statusCode}`, referer: (sentHeaders.get(d.requestId) || {}).referer || "" }]);
    }
    return;
  }
  const sent = sentHeaders.get(d.requestId) || {};
  addMediaFor(d, [{ url: d.url, kind, size, audio: /^audio\//i.test(type), time: Date.now(), via: "net", referer: sent.referer || "" }]);
}, { urls: ["http://*/*", "https://*/*"], types: ["media", "xmlhttprequest", "other"] }, ["responseHeaders"]);

chrome.tabs.onUpdated.addListener((tabId, info) => {
  // A new page, not an in-page (pushState) change: single-page players keep streaming across those.
  if (info.url && info.status === "loading") chrome.storage.session.remove([mediaKey(tabId), bodyKey(tabId)]);
});
chrome.tabs.onRemoved.addListener((tabId) => chrome.storage.session.remove([mediaKey(tabId), bodyKey(tabId)]));

// ---------------------------------------------------------------- downloads (files)

async function downloadState(id) {
  const [d] = await chrome.downloads.search({ id });
  if (!d) return { state: "missing" };
  return { state: d.state, error: d.error, bytes: d.bytesReceived, total: d.totalBytes, filename: d.filename };
}

// ---------------------------------------------------------------- messages

// Let content scripts read download progress (for the floating progress bubble).
chrome.storage.session.setAccessLevel({ accessLevel: "TRUSTED_AND_UNTRUSTED_CONTEXTS" });

// Links the page scripts found (page-sniffer.js / page-relay.js), from any frame of the tab.
function noteMedia(msg, sender) {
  if (sender.tab?.id == null || !Array.isArray(msg.entries)) return;
  const KINDS = new Set(["hls", "dash", "file", "sub", "mse", "bin", "fail"]); // bin / fail: for the debug report only
  const entries = msg.entries.filter((e) => e && typeof e.url === "string" && KINDS.has(e.kind)).slice(0, 60)
    .map((e) => ({ url: e.url.slice(0, 2000), kind: e.kind, via: String(e.via || "page").slice(0, 12), time: Date.now(), size: Number(e.size) || 0,
      audio: /\.(mp3|m4a|aac|ogg|opus|flac|wav)(?:$|[?#])/i.test(e.url),
      referer: /^https?:/.test(e.frame || "") ? e.frame.slice(0, 2000) : "",
      info: String(e.info || "").slice(0, 100),
      lang: String(e.lang || "").slice(0, 40), label: String(e.label || "").slice(0, 80), mime: String(e.mime || "").slice(0, 100) }));
  if (entries.length) addMedia(sender.tab.id, entries);
  for (const e of msg.entries) {
    if (typeof e?.body === "string" && typeof e.url === "string" && e.body.length <= 600_000
      && (/^\s*#EXTM3U/.test(e.body.slice(0, 64)) || /<MPD[\s>]/.test(e.body.slice(0, 3000)))) addBody(sender.tab.id, e.url.slice(0, 2000), e.body);
  }
}

// A text report for bug reports: what was seen on this tab and how. Links are shortened, nothing secret
// (cookies, headers) is included.
const shortUrl = (u) => {
  try {
    const x = new URL(u);
    const p = x.pathname.length > 110 ? x.pathname.slice(0, 55) + "…" + x.pathname.slice(-40) : x.pathname;
    return x.hostname + p + (x.search ? " ?" + x.search.slice(1, 40) + (x.search.length > 41 ? "…" : "") : "");
  } catch { return String(u).slice(0, 120); }
};
async function diagnostics(sender) {
  const tabId = sender.tab?.id;
  if (tabId == null) return { ok: false, error: "no tab" };
  await mediaChain;
  const media = (await chrome.storage.session.get({ [mediaKey(tabId)]: [] }))[mediaKey(tabId)];
  const bodies = (await chrome.storage.session.get({ [bodyKey(tabId)]: [] }))[bodyKey(tabId)];
  const lines = [`Page: ${shortUrl(sender.tab.url || "")}`, `Extension 2.1 · ${media.length} stream entries, ${bodies.length} playlist copies`, ""];
  for (const m of media.slice(-100)) {
    lines.push(`[${m.kind}] via=${m.via || "?"}${m.size ? ` size=${m.size}` : ""}${m.referer ? ` referer=${shortUrl(m.referer)}` : ""}${m.mime ? ` mime=${m.mime}` : ""}${m.info ? ` [${m.info}]` : ""}\n   ${shortUrl(m.url)}`);
  }
  if (bodies.length) lines.push("", "Playlist copies (first lines):");
  for (const [u, text] of bodies) {
    lines.push(`- ${shortUrl(u)} (${text.length} chars)`);
    for (const l of text.split(/\r?\n/).filter(Boolean).slice(0, 8)) lines.push("    " + (/^https?:|^[\w./-]+\.(m3u8|ts|m4s|mp4|png|jpg)/i.test(l) ? shortUrl(new URL(l, u).href) : l.slice(0, 140)));
  }
  return { ok: true, text: lines.join("\n") };
}

const FROM_PAGES = new Set(["download", "info", "list", "probe", "play", "cancel", "reveal", "clear", "ping"]);
const isYouTube = (url) => { try { return /(^|\.)youtube\.com$|^youtu\.be$/.test(new URL(url).hostname); } catch { return false; } };

async function fromPage(msg, sender) {
  const payload = { ...msg.payload };
  if (["download", "info", "list", "probe", "play"].includes(msg.type)) {
    if (isYouTube(payload.url)) {
      payload.cookies = await youtubeCookie();
      await setCookieRule(payload.cookies);
    } else if (!payload.direct && sender.tab?.id != null) {
      // Other sites: the media this tab loaded, and its title. Every frame rescans its page first.
      if (msg.type === "probe" && !payload.sourceUrl) {
        chrome.tabs.sendMessage(sender.tab.id, { type: "rescan" }, () => void chrome.runtime.lastError);
        await new Promise((r) => setTimeout(r, 600));
        await mediaChain;
      }
      const key = mediaKey(sender.tab.id);
      payload.media = (await chrome.storage.session.get({ [key]: [] }))[key];
      payload.bodies = Object.fromEntries((await chrome.storage.session.get({ [bodyKey(sender.tab.id)]: [] }))[bodyKey(sender.tab.id)]);
      payload.title ||= sender.tab.title;
      if (msg.type === "download" || msg.type === "probe") await setMediaRules(sender.tab.url || payload.url, payload.media);
    }
  }
  if (msg.type === "download") ({ parallel: payload.parallel } = await chrome.storage.sync.get({ parallel: 3 }));
  return toEngine(msg.type, payload);
}

async function fromEngine(msg) {
  switch (msg.type) {
    case "engine-ready":
      markReady?.();
      return { ok: true };
    case "jobs":
      await chrome.storage.session.set({ jobs: msg.jobs, dir: msg.dir });
      return { ok: true };
    case "saveUrl":
      try {
        const id = await chrome.downloads.download({ url: msg.url, filename: msg.filename, conflictAction: "uniquify", saveAs: false });
        return { id };
      } catch (e) {
        return { error: String(e.message || e) };
      }
    case "downloadState":
      return downloadState(msg.id);
    case "cancelDownload":
      await chrome.downloads.cancel(msg.id).catch(() => {});
      return { ok: true };
    case "reveal":
      if (msg.id != null && (await downloadState(msg.id)).state === "complete") chrome.downloads.show(msg.id);
      else chrome.downloads.showDefaultFolder();
      return { ok: true };
  }
  return { ok: false };
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  let work;
  if (msg?.type === "media-note" && !msg.target) { noteMedia(msg, sender); return; }
  if (msg?.type === "diagnostics" && !msg.target) { diagnostics(sender).then(sendResponse, (e) => sendResponse({ ok: false, error: String(e) })); return true; }
  if (msg?.target === "bg") work = fromEngine(msg);
  else if (!msg?.target && FROM_PAGES.has(msg?.type)) work = fromPage(msg, sender);
  else return;
  work.then(sendResponse, (e) => sendResponse({ ok: false, error: String(e?.message || e) }));
  return true;
});

// Right-click menu on any page, video or link.
chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.create({
    id: "ytdl-download",
    title: "Download video with YT Downloader",
    contexts: ["page", "video", "audio", "link"],
    documentUrlPatterns: ["http://*/*", "https://*/*"],
  });
});

chrome.contextMenus.onClicked.addListener((info, tab) => {
  if (info.menuItemId !== "ytdl-download" || !tab?.id) return;
  const src = /^https?:/.test(info.srcUrl || "") ? info.srcUrl : "";
  chrome.tabs.sendMessage(tab.id, { type: "open-dialog", url: info.linkUrl || info.pageUrl || tab.url, src },
    { frameId: 0 }, () => void chrome.runtime.lastError);
});

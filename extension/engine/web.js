// Any other site: no per-site code. The video is whatever the page itself loaded or declares, collected by
// background.js (network log) and page-sniffer.js / page-relay.js (fetch/XHR replies, <video> tags, meta tags,
// links in the page's scripts): plain files, HLS playlists and DASH manifests, plus subtitle tracks.
//   probe()    -> every stream found (the dialog lists them), qualities, audio tracks, subtitle tracks
//   download() -> the chosen stream, or the next one if it fails
import { tempFile, removeTemp } from "./store.js";
import { AUDIO, fileInput, mux, toAudio, toMp4, urlInput } from "./media.js";
import { bodies, cachedFetch } from "./cache.js";
import { downloadHls, looksDisguised, attrs } from "./hls.js";
import { audioGroups, fetchRepresentation, parseMpd, pickAudio, pickVideo, segmentUrls } from "./dash.js";

const FILE_EXT = /\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|aac|ogg|oga|opus|wav|flac)(?:$|[?#])/i;
const AUDIO_EXT = /\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)(?:$|[?#])/i;
const HLS_URL = /\.m3u8(?:$|[/?#&])|[?&]format=m3u8/i;
const DASH_URL = /\.mpd(?:$|[/?#&])/i;
const SUB_EXT = /\.(vtt|srt|ttml|dfxp|ass|ssa|sbv)(?:$|[?#])/i;

// Facebook-style progressive links ask for one byte range in the URL; drop it to get the whole file.
const wholeFile = (url) => {
  try {
    const u = new URL(url);
    for (const k of ["bytestart", "byteend", "range"]) u.searchParams.delete(k);
    return u.href;
  } catch { return url; }
};

// "HTTP 403 from some.host (the site refused...)" instead of a bare status.
function httpError(r, url) {
  let where = "";
  try { const u = new URL(url); where = u.hostname + (u.pathname.length > 150 ? u.pathname.slice(0, 70) + "…" + u.pathname.slice(-70) : u.pathname) + (u.search ? " (+query)" : ""); } catch {}
  const why = [401, 403, 404, 410].includes(r.status) ? " (refused or expired: the site may check where the request comes from, or the link is single-use)" : "";
  return new Error(`HTTP ${r.status} from ${where}${why}`);
}

async function getText(url, ms = 15000) {
  if (bodies.has(url)) return bodies.get(url); // the page's own copy (some links work only once)
  const r = await fetch(url, { credentials: "include", signal: AbortSignal.timeout(ms) });
  if (!r.ok) throw httpError(r, url);
  return r.text();
}

// HLS: variants from a master playlist (or one variant for a media playlist), duration, audio and
// subtitle renditions.
async function readHls(url) {
  const text = await getText(url, 10000);
  if (!text.startsWith("#EXTM3U")) throw new Error("not an HLS playlist");
  const variants = [], audios = [], subs = [];
  const lines = text.split(/\r?\n/);
  lines.forEach((line, i) => {
    if (line.startsWith("#EXT-X-STREAM-INF:")) {
      const res = /RESOLUTION=(\d+)x(\d+)/.exec(line);
      const bw = Number(/[:,]BANDWIDTH=(\d+)/.exec(line)?.[1] || 0);
      const uri = lines.slice(i + 1).find((l) => l && !l.startsWith("#"));
      if (uri) variants.push({ h: res ? Math.min(+res[1], +res[2]) : 0, bandwidth: bw, url: new URL(uri, url).href, audioGroup: attrs(line.slice(18)).AUDIO || "" });
    } else if (line.startsWith("#EXT-X-MEDIA:")) {
      const a = attrs(line.slice(13));
      if (!a.URI) return;
      const entry = { url: new URL(a.URI, url).href, name: a.NAME || "", lang: a.LANGUAGE || "", group: a["GROUP-ID"] || "" };
      if (a.TYPE === "AUDIO" && !audios.some((x) => x.url === entry.url)) audios.push(entry);
      else if (a.TYPE === "SUBTITLES" || a.TYPE === "CLOSED-CAPTIONS") subs.push(entry);
    }
  });
  let duration = null, live = false;
  const media = variants.length ? variants.sort((a, b) => b.bandwidth - a.bandwidth)[0].url : url;
  try {
    const m = media === url ? text : await getText(media, 10000);
    duration = [...m.matchAll(/#EXTINF:([\d.]+)/g)].reduce((s, x) => s + Number(x[1]), 0) || null;
    if (!/#EXT-X-ENDLIST/.test(m)) { duration = null; live = !/#EXT-X-PLAYLIST-TYPE:VOD/.test(m); }
  } catch {}
  return { variants, audios, subs, duration, live, audioOnly: variants.length > 0 && variants.every((v) => !v.h) && /CODECS="mp4a[^",]*"/.test(text) };
}

// DASH: parsed manifest. Throws for live and DRM-protected streams.
async function readDash(url) {
  const dash = parseMpd(await getText(url, 10000), url);
  if (dash.drm) throw new Error("This video is DRM-protected and can't be downloaded");
  if (!dash.video.length && !dash.audio.length) throw new Error("No playable streams in this manifest");
  return dash;
}

const typeOf = (u) => HLS_URL.test(u) ? "hls" : DASH_URL.test(u) ? "dash" : FILE_EXT.test(u) ? "file" : null;
const nameOf = (u) => {
  try { const x = new URL(u); return decodeURIComponent(x.pathname.split("/").filter(Boolean).pop() || x.hostname).slice(-48); } catch { return u.slice(-48); }
};
const fmtSize = (b) => !b ? "" : b >= 1e9 ? (b / 1e9).toFixed(1) + " GB" : Math.max(1, Math.round(b / 1e6)) + " MB";
const fmtDur = (s) => {
  if (!s) return "";
  s = Math.round(s);
  const h = (s / 3600) | 0, m = ((s % 3600) / 60) | 0;
  return h ? `${h}h ${m}m` : `${m}m ${s % 60}s`;
};

// ---------------------------------------------------------------- discovery

// Every stream the page might be showing, best guess first: the page's own URL / <video> src, then what the
// page loaded (newest HLS, DASH, then the biggest files). Nothing is fetched yet.
function gather({ url, src, media = [] }) {
  const raw = [], seen = new Set();
  const add = (c) => { if (!seen.has(c.url)) { seen.add(c.url); raw.push(c); } };
  for (const u of [url, src]) {
    const t = u && /^https?:/.test(u) && typeOf(u);
    if (t) add({ type: t, url: t === "file" ? wholeFile(u) : u, audio: AUDIO_EXT.test(u), via: "page" });
  }
  // Players often try several mirrors and move on when one is dead, so the page mentions streams that never
  // worked. Rank by how we learned of them: ones the page really loaded first, links only found in text last.
  const newest = [...media].sort((a, b) => rank(a) - rank(b) || b.time - a.time);
  for (const kind of ["hls", "dash"]) for (const m of newest.filter((x) => x.kind === kind).slice(0, 12)) add({ type: kind, url: m.url, via: m.via });
  const files = newest.filter((m) => m.kind === "file" && !(m.size > 0 && m.size < 64_000)) // skip blips, not short clips
    .sort((a, b) => rank(a) - rank(b) || (b.size || 0) - (a.size || 0));
  for (const m of files.slice(0, 12)) add({ type: "file", url: wholeFile(m.url), audio: m.audio, size: m.size, via: m.via });
  return raw.map((c, i) => [c, i]).sort((a, b) => rank(a[0]) - rank(b[0]) || a[1] - b[1]).map((x) => x[0]);
}

// 0: the page already got this playlist (we hold its copy) · 1: seen being loaded · 2: in the page's tags · 3: found in page text
function rank(m) {
  if (bodies.has(m.url)) return 0;
  if (/^(net|fetch|xhr|body|element|page|sniff)$/.test(m.via)) return 1;
  if (/^(dom|meta|ldjson)$/.test(m.via)) return 2;
  return 3;
}

// Links that came from reading page text (not seen on the network) may be dead or not media at all.
async function verifyFile(c) {
  try {
    let r = await fetch(c.url, { method: "HEAD", credentials: "include", signal: AbortSignal.timeout(6000) });
    if (!r.ok) r = await fetch(c.url, { headers: { Range: "bytes=0-0" }, credentials: "include", signal: AbortSignal.timeout(6000) });
    if (!r.ok) return false;
    const type = r.headers.get("content-type") || "";
    if (/text\/html|json/i.test(type)) return false;
    c.size = Number(r.headers.get("content-range")?.split("/")[1] || r.headers.get("content-length")) || c.size || 0;
    if (c.size && c.size < 64_000) return false;
    c.audio ||= /^audio\//i.test(type);
    return true;
  } catch { return false; }
}

function label(c) {
  if (c.type === "file") {
    const ext = (FILE_EXT.exec(c.url)?.[1] || "file").toUpperCase();
    return [`${c.audio ? "Audio" : "Video"} file · ${ext}`, fmtSize(c.size)].filter(Boolean).join(" · ");
  }
  const d = c.type === "hls" ? c.hls : c.dash;
  const hs = c.type === "hls" ? d.variants.map((v) => v.h) : d.video.map((v) => Math.min(v.w || 1e9, v.h || 1e9)).filter((h) => h < 1e9);
  const top = Math.max(0, ...hs);
  return [c.type === "hls" ? "HLS stream" : "DASH stream", top ? `up to ${top}p` : "audio only", fmtDur(d.duration)].filter(Boolean).join(" · ");
}

// -> { cands (resolved, in priority order), subs, mse, errors }
async function discover(req) {
  const raw = gather(req);
  const errors = [];
  let resolved = await Promise.all(raw.map(async (c) => {
    try {
      if (c.type === "hls") {
        c.hls = await readHls(c.url);
        if (c.hls.live) throw new Error("Live streams can't be downloaded");
        c.hls.disguised = await looksDisguised(c.hls.variants[0]?.url || c.url); // segments wrapped in a fake image header
      } else if (c.type === "dash") c.dash = await readDash(c.url);
      else if (c.via !== "net" && c.via !== "page" && !(await verifyFile(c))) return null;
      return c;
    } catch (e) {
      // say how we learned of this link: "net" = seen loading, "scan" = found as text in the page's data
      errors.push(new Error(`${e.message} [found via ${c.via || "page"}${bodies.has(c.url) ? ", page copy" : ""}]`));
      return null;
    }
  }));
  resolved = resolved.filter(Boolean);
  // Variant / audio / subtitle playlists of a master playlist are not separate videos.
  const children = new Set();
  for (const c of resolved) if (c.type === "hls") for (const x of [...c.hls.variants, ...c.hls.audios, ...c.hls.subs]) children.add(x.url);
  const cands = resolved.filter((c) => !(c.type === "hls" && children.has(c.url)));
  for (const c of cands) { c.label = label(c); c.detail = nameOf(c.url); }
  const subs = [];
  const seen = new Set();
  const addSub = (s) => { if (!seen.has(s.url)) { seen.add(s.url); subs.push(s); } };
  for (const m of req.media || []) {
    if (m.kind === "sub") addSub({ id: m.url, url: m.url, type: "file", lang: m.lang || "", name: m.label || m.lang || nameOf(m.url) });
  }
  return { cands, subs, mse: (req.media || []).some((m) => m.kind === "mse"), errors, time: Date.now() };
}

// Subtitle / audio-track choices that belong to one stream.
function extras(s, c) {
  const subs = [...s.subs];
  const audioTracks = [];
  if (c.type === "hls") {
    for (const x of c.hls.subs) subs.push({ id: x.url, url: x.url, type: "hls", lang: x.lang, name: x.name || x.lang || nameOf(x.url) });
    c.hls.audios.forEach((a, i) => audioTracks.push({ id: String(i), label: a.name || a.lang || `Track ${i + 1}` }));
  } else if (c.type === "dash") {
    for (const r of c.dash.text) {
      const rep = { id: `dash:${c.url}#${r.id}`, type: "dash", rep: r, lang: r.lang, name: r.label || r.lang || `Subtitles ${r.id}` };
      if (/vtt|ttml|subrip/i.test(r.mime) && !subs.some((x) => x.id === rep.id || x.url === r.base)) subs.push(rep);
    }
    for (const g of audioGroups(c.dash.audio)) audioTracks.push(g);
  }
  return { subs: subs.slice(0, 40), audioTracks: audioTracks.length > 1 ? audioTracks : [] };
}

const sessions = new Map(); // page url -> discover() result, for the dialog's later calls

async function session(req, { fresh = false } = {}) {
  let s = sessions.get(req.url);
  if (!s || fresh) {
    s = await discover(req);
    if (sessions.size > 20) sessions.delete(sessions.keys().next().value);
    sessions.set(req.url, s);
  }
  return s;
}

function noStreamError(s) {
  if (s.errors.length) {
    const special = s.errors.find((e) => /DRM|Live/.test(e.message));
    if (special) return special;
    const all = [...new Set(s.errors.map((e) => e.message))];
    return new Error(all.length > 1 ? `${all.length} streams found, none usable: ${all.slice(0, 4).join(" | ")}` : all[0]);
  }
  if (s.mse) return new Error("This site plays video from memory (a blob stream) and no download link could be found. Let it play for a few seconds, then try again.");
  return new Error("No video found on this page. Start playing the video, then try again.");
}

export async function probe(req) {
  // Switching stream in the dialog re-uses the last scan; opening the dialog scans again.
  const s = await session(req, { fresh: !req.sourceUrl });
  if (!s.cands.length) throw noStreamError(s);
  const source = s.cands.find((c) => c.url === req.sourceUrl) || s.cands[0];
  const host = (() => { try { return new URL(req.url).hostname.replace(/^www\./, ""); } catch { return ""; } })();
  const out = { kind: "video", title: req.title || host, uploader: host, duration: null, thumbnail: req.thumbnail || null,
    audioSize: 0, hasVideo: true, heights: [],
    sources: s.cands.map((c) => ({ id: c.url, label: c.label, detail: c.detail })), sourceId: source.url,
    ...extras(s, source) };
  if (source.type === "dash") {
    const d = source.dash;
    out.duration = d.duration;
    out.hasVideo = d.video.length > 0;
    const best = new Map();
    for (const r of d.video) {
      const h = Math.min(r.w || 1e9, r.h || 1e9);
      if (h < 1e9 && (!best.has(h) || best.get(h) < r.bandwidth)) best.set(h, r.bandwidth);
    }
    const audioBw = pickAudio(d.audio)?.bandwidth || 0;
    out.heights = [...best].sort((a, b) => b[0] - a[0])
      .map(([h, bw]) => ({ h, size: d.duration ? Math.round((bw + audioBw) / 8 * d.duration) : 0 }));
  } else if (source.type === "hls") {
    const h = source.hls;
    out.duration = h.duration;
    out.hasVideo = !h.audioOnly;
    const best = new Map();
    for (const v of h.variants) if (v.h && (!best.has(v.h) || best.get(v.h) < v.bandwidth)) best.set(v.h, v.bandwidth);
    out.heights = [...best].sort((a, b) => b[0] - a[0])
      .map(([hh, bw]) => ({ h: hh, size: h.duration && bw ? Math.round(bw / 8 * h.duration) : 0 }));
  } else {
    out.hasVideo = !source.audio;
  }
  return out;
}

// ---------------------------------------------------------------- download

const safeExt = (url, fallback) => (FILE_EXT.exec(url)?.[1] || fallback).toLowerCase();

// -> { tmp, ext } in temp storage, or { url, ext } for a plain file the browser can save directly.
// Tries the chosen stream; when none was chosen and it fails, the other streams found on the page.
export async function download(req, opts) {
  const s = await session(req);
  if (!s.cands.length) throw noStreamError(s);
  const picked = req.sourceUrl && s.cands.find((c) => c.url === req.sourceUrl);
  const order = picked ? [picked] : s.cands;
  let first = null;
  for (const c of order) {
    try {
      return await downloadOne(c, req, opts);
    } catch (e) {
      if (opts.signal?.aborted) throw e;
      console.warn("stream failed, trying the next", c.url, e);
      first ??= e;
    }
  }
  throw first;
}

// mediabunny says "Input has an unsupported or unrecognizable format" when the bytes aren't media at all
// (a block page, encrypted or scrambled segments) or are a codec/container it can't read.
const headNote = (e) => { const m = /\[data starts[^\]]*\]/.exec(e?.message || ""); return m ? " " + m[0] : ""; };
const unreadable = (e, what) => /unsupported or unrecognizable|can't (save|convert)/i.test(e?.message || "")
  ? new Error(`Downloaded ${what}, but it isn't a video format the extension can read${/can't/.test(e.message) ? ` (${e.message})` : ""}. The site may scramble or encrypt its segments.${headNote(e)}`)
  : e;

async function downloadOne(source, req, opts) {
  const withTrack = { ...opts, audioTrack: req.audioTrack };
  try {
    if (source.type === "hls" && source.hls.disguised) return await downloadHls(source, req, withTrack);
    return await downloadOne2(source, req, opts);
  } catch (e) {
    // The built-in HLS reader couldn't make sense of the segments: try our own downloader before giving up.
    if (source.type === "hls" && !source.hls.disguised && /unrecognizable/.test(e?.message || "") && !opts.signal?.aborted) {
      try { return await downloadHls(source, req, withTrack); } catch (e2) { throw unreadable(e2, "the HLS stream"); }
    }
    throw unreadable(e, `the ${source.type === "file" ? "file" : source.type.toUpperCase() + " stream"}`);
  }
}

async function downloadOne2(source, req, { mode, quality, audioFormat, audioBitrate, signal, onProgress, title }) {
  const audioTrack = req.audioTrack;
  if (mode !== "audio" && source.type === "file") return { url: source.url, ext: safeExt(source.url, "mp4") };
  if (mode === "audio" && source.type === "file" && AUDIO_EXT.test(source.url) && safeExt(source.url) === audioFormat) {
    return { url: source.url, ext: audioFormat };
  }
  if (source.type === "dash") return downloadDash(source.dash, req, { mode, quality, audioFormat, audioBitrate, audioTrack, signal, onProgress, title });
  const input = urlInput(source.url, cachedFetch);
  const out = await tempFile("out");
  try {
    const tags = { title: title || undefined, comment: req.url };
    const audioIndex = audioTrack != null && audioTrack !== "" ? Number(audioTrack) : undefined;
    if (mode === "audio") {
      const kind = AUDIO[audioFormat] ? audioFormat : "mp3";
      await toAudio(input, out.handle, kind, { bitrate: audioBitrate, audioIndex, tags, signal, onProgress });
      const label = kind === "mp3" ? `MP3 ${audioBitrate || 320}k` : kind.toUpperCase();
      return { tmp: out, ext: AUDIO[kind].ext, label };
    }
    // Video track nearest the chosen quality (short side), from not above it.
    const tracks = await input.getVideoTracks();
    const side = (t) => Math.min(t.displayWidth, t.displayHeight);
    const sorted = tracks.sort((a, b) => side(b) - side(a));
    const pickT = quality ? sorted.find((t) => side(t) <= quality) || sorted.at(-1) : sorted[0];
    await toMp4(input, out.handle, { videoTrack: pickT, audioIndex, tags, signal, onProgress });
    return { tmp: out, ext: "mp4" };
  } catch (e) {
    await removeTemp(out.name);
    throw e;
  } finally {
    input.dispose();
  }
}

async function downloadDash(dash, req, { mode, quality, audioFormat, audioBitrate, audioTrack, signal, onProgress, title }) {
  const audio = pickAudio(dash.audio, audioTrack);
  const video = mode === "audio" && audio ? null : pickVideo(dash.video, quality);
  const reps = [video, mode === "audio" ? (video ? null : audio) : audio].filter(Boolean);
  if (!reps.length) throw new Error("No stream to download");
  const temps = [];
  const out = await tempFile("out");
  temps.push(out);
  try {
    const share = reps.map(() => 0);
    const files = await Promise.all(reps.map((r, i) => fetchRepresentation(r, {
      signal,
      onSegment: (f) => { share[i] += f; onProgress?.(0.9 * share.reduce((a, b) => a + b, 0) / reps.length); },
    }).then((f) => { temps.push(f); return f; })));
    const tags = { title: title || undefined, comment: req.url };
    const prog = (p) => onProgress?.(0.9 + 0.1 * p);
    // First bytes of what was downloaded, to say what it really is if the muxer can't read it.
    const withHead = async (fn) => {
      try { return await fn(); } catch (e) {
        if (/unrecognizable/.test(e?.message || "")) {
          const head = new Uint8Array(await (await files[0].handle.getFile()).slice(0, 12).arrayBuffer());
          e.message += ` [data starts with ${[...head].map((b) => b.toString(16).padStart(2, "0")).join(" ")}]`;
        }
        throw e;
      }
    };
    if (mode === "audio") {
      const kind = AUDIO[audioFormat] ? audioFormat : "mp3";
      const input = fileInput(await files[0].handle.getFile());
      try { await withHead(() => toAudio(input, out.handle, kind, { bitrate: audioBitrate, tags, signal, onProgress: prog })); } finally { input.dispose(); }
      const label = kind === "mp3" ? `MP3 ${audioBitrate || 320}k` : kind.toUpperCase();
      return { tmp: out, ext: AUDIO[kind].ext, label };
    }
    if (files.length === 2) {
      await withHead(async () => mux(await files[0].handle.getFile(), await files[1].handle.getFile(), out.handle, { tags, signal, onProgress: prog }));
    } else {
      const input = fileInput(await files[0].handle.getFile());
      try { await withHead(() => toMp4(input, out.handle, { tags, signal, onProgress: prog })); } finally { input.dispose(); }
    }
    temps.shift(); // keep the result
    return { tmp: out, ext: "mp4" };
  } finally {
    for (const t of temps) await removeTemp(t.name);
  }
}

// ---------------------------------------------------------------- subtitles

// WebVTT pieces (HLS / DASH segments) -> one file: only the first keeps its header.
function joinVtt(parts) {
  const body = (t, first) => {
    t = t.replace(/^﻿/, "").replace(/^X-TIMESTAMP-MAP=.*\r?\n?/gm, "");
    return (first ? t : t.replace(/^WEBVTT[^\n]*\n(?:[^\n]+\n)*?\r?\n/, "")).trim();
  };
  return parts.map((t, i) => body(t, i === 0)).filter(Boolean).join("\n\n") + "\n";
}

async function fetchText(url, signal) {
  const r = await fetch(url, { credentials: "include", signal });
  if (!r.ok) throw httpError(r, url);
  return r.text();
}

// id = a subtitle id from probe() -> { text, ext, name }
export async function subtitle(req, id, signal) {
  const s = await session(req);
  const all = [...s.subs];
  for (const c of s.cands) all.push(...extras({ subs: [] }, c).subs);
  const sub = all.find((x) => x.id === id);
  if (!sub) throw new Error("Subtitle track not found");
  let text;
  if (sub.type === "hls") {
    const pl = await fetchText(sub.url, signal);
    const urls = pl.split(/\r?\n/).filter((l) => l && !l.startsWith("#")).map((l) => new URL(l, sub.url).href);
    if (!urls.length) throw new Error("Empty subtitle playlist");
    const parts = [];
    for (const u of urls) parts.push(await fetchText(u, signal));
    text = parts.length === 1 ? parts[0] : joinVtt(parts);
  } else if (sub.type === "dash") {
    const urls = segmentUrls(sub.rep);
    if (urls.length === 1) text = await fetchText(urls[0], signal);
    else if (/vtt/i.test(sub.rep.mime)) text = joinVtt(await Promise.all(urls.map((u) => fetchText(u, signal))));
    else throw new Error("This subtitle format isn't supported");
  } else {
    text = await fetchText(sub.url, signal);
  }
  const ext = SUB_EXT.exec(sub.url || "")?.[1]?.toLowerCase()
    || (text.trimStart().startsWith("WEBVTT") ? "vtt" : /<tt[\s>]/.test(text) ? "ttml" : /^\d+\s*\r?\n\d\d:\d\d/.test(text.trimStart()) ? "srt" : "vtt");
  return { text, ext: ext === "dfxp" ? "ttml" : ext, name: sub.name || sub.lang || "subtitles" };
}

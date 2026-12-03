// HLS downloader of our own, for streams mediabunny's built-in HLS reader can't read: segments hidden behind
// a fake image header (".png" / ".jpg" that are really MPEG-TS), which the muxer sees as "unrecognizable".
// Downloads the segments (with retries), removes the junk in front, decrypts AES-128, joins them into one
// temp file, and hands it to the muxer like any other file.
import { tempFile, removeTemp } from "./store.js";
import { AUDIO, fileInput, mux, toAudio, toMp4 } from "./media.js";
import { fetchInOrder, trimToMedia } from "./dash.js";
import { bodies } from "./cache.js";

export const attrs = (line) => {
  const out = {};
  for (const m of line.matchAll(/([A-Z0-9-]+)=("[^"]*"|[^,]*)/g)) out[m[1]] = m[2].replace(/^"|"$/g, "");
  return out;
};

async function getText(url, signal) {
  if (bodies.has(url)) return bodies.get(url); // the page's own copy
  const r = await fetch(url, { credentials: "include", signal });
  if (!r.ok) throw new Error(`HTTP ${r.status} reading the playlist`);
  return r.text();
}

// Media playlist -> { init, segments:[{ url, key, seq }] }
export function parseMedia(text, url) {
  const abs = (u) => new URL(u, url).href;
  let seq = 0, key = null, map = null, expect = false;
  const segments = [];
  for (const line of text.split(/\r?\n/)) {
    if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) seq = Number(line.split(":")[1]) || 0;
    else if (line.startsWith("#EXT-X-KEY:")) {
      const a = attrs(line.slice(11));
      if (a.METHOD === "NONE") key = null;
      else if (a.METHOD === "AES-128") key = { uri: abs(a.URI), iv: a.IV || null };
      else throw new Error(`This stream uses ${a.METHOD} encryption, which can't be removed`);
    } else if (line.startsWith("#EXT-X-MAP:")) {
      const a = attrs(line.slice(11));
      if (a.BYTERANGE) throw new Error("Byte-range HLS isn't supported by the fallback downloader");
      map = { url: abs(a.URI), key };
    } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
      throw new Error("Byte-range HLS isn't supported by the fallback downloader");
    } else if (line.startsWith("#EXTINF:")) expect = true;
    else if (line && !line.startsWith("#") && expect) {
      segments.push({ url: abs(line.trim()), key, seq: seq + segments.length });
      expect = false;
    }
  }
  if (!segments.length) throw new Error("The playlist has no segments");
  return { init: map, segments };
}

const ivBytes = (iv, seq) => {
  const out = new Uint8Array(16);
  if (iv) {
    const hex = iv.replace(/^0x/i, "").padStart(32, "0");
    for (let i = 0; i < 16; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  } else {
    new DataView(out.buffer).setUint32(12, seq >>> 0); // default IV: the segment's sequence number
  }
  return out;
};

// Does the first segment of this playlist start like real media? false = it is wrapped in something else
// (a fake image header...), so the built-in reader can't use it but this downloader can.
export async function looksDisguised(playlistUrl, signal) {
  try {
    const pl = parseMedia(await getText(playlistUrl, signal), playlistUrl);
    if (pl.segments[0].key) return false; // encrypted: can't judge by the first bytes
    const first = pl.init?.url || pl.segments[0].url;
    const r = await fetch(first, { credentials: "include", signal });
    if (!r.ok) return false;
    const d = new Uint8Array(await r.arrayBuffer());
    return trimToMedia(d).length !== d.length; // something was in front
  } catch { return false; }
}

// A media playlist's segments -> one temp file (fMP4 / TS). onSegment(fraction of this file).
export async function fetchPlaylist(url, { signal, onSegment }) {
  const pl = parseMedia(await getText(url, signal), url);
  const keys = new Map();
  const keyFor = async (k) => {
    if (!keys.has(k.uri)) {
      keys.set(k.uri, (async () => {
        const r = await fetch(k.uri, { credentials: "include", signal });
        if (!r.ok) throw new Error(`HTTP ${r.status} fetching the decryption key`);
        return crypto.subtle.importKey("raw", await r.arrayBuffer(), "AES-CBC", false, ["decrypt"]);
      })());
    }
    return keys.get(k.uri);
  };
  const items = [...(pl.init ? [{ url: pl.init.url, key: pl.init.key, seq: 0 }] : []), ...pl.segments];
  const encrypted = items.some((x) => x.key);
  return fetchInOrder(items.map((x) => x.url), {
    signal, onSegment, mpdUrl: url,
    trim: !encrypted, // ciphertext has to be decrypted before the junk in front can be found
    transform: async (data, i) => {
      const it = items[i];
      if (it.key) {
        if (data.length % 16 !== 0) data = data.subarray(0, data.length - (data.length % 16));
        data = new Uint8Array(await crypto.subtle.decrypt({ name: "AES-CBC", iv: ivBytes(it.key.iv, it.seq) }, await keyFor(it.key), data));
        data = trimToMedia(data);
      }
      return data;
    },
  });
}

// Picks the rendition for `quality` (short side) like pickVideo in dash.js.
function pickVariant(variants, quality) {
  const vs = variants.filter((v) => v.h).sort((a, b) => b.h - a.h || b.bandwidth - a.bandwidth);
  if (!vs.length) return variants.sort((a, b) => b.bandwidth - a.bandwidth)[0] || null;
  return (quality ? vs.find((v) => v.h <= quality) : vs[0]) || vs.at(-1);
}

// -> { tmp, ext, label? } like web.js's other downloaders.
export async function downloadHls(source, req, { mode, quality, audioFormat, audioBitrate, audioTrack, signal, onProgress, title }) {
  const h = source.hls;
  const variant = h.variants.length ? pickVariant(h.variants, quality) : { url: source.url, audioGroup: "" };
  // Separate audio rendition for that variant, if the master playlist has one.
  const group = h.audios.filter((a) => a.group === variant.audioGroup);
  const audioPool = group.length ? group : [];
  const ai = audioTrack != null && audioTrack !== "" ? Number(audioTrack) : -1;
  const audio = audioPool.length ? (ai >= 0 && h.audios[ai] && audioPool.includes(h.audios[ai]) ? h.audios[ai] : audioPool[0]) : null;
  const wantVideo = mode !== "audio" || !audio;
  const jobs = [wantVideo ? variant.url : null, audio ? audio.url : null].filter(Boolean);

  const temps = [];
  const out = await tempFile("out");
  temps.push(out);
  try {
    const share = jobs.map(() => 0);
    const files = await Promise.all(jobs.map((u, i) => fetchPlaylist(u, {
      signal,
      onSegment: (f) => { share[i] += f; onProgress?.(0.9 * share.reduce((a, b) => a + b, 0) / jobs.length); },
    }).then((f) => { temps.push(f); return f; })));
    const tags = { title: title || undefined, comment: req.url };
    const prog = (p) => onProgress?.(0.9 + 0.1 * p);
    const open = async (f) => fileInput(await f.handle.getFile());
    if (mode === "audio") {
      const kind = AUDIO[audioFormat] ? audioFormat : "mp3";
      const input = await open(files[wantVideo ? 0 : jobs.length - 1]);
      try { await toAudio(input, out.handle, kind, { bitrate: audioBitrate, tags, signal, onProgress: prog }); } finally { input.dispose(); }
      const label = kind === "mp3" ? `MP3 ${audioBitrate || 320}k` : kind.toUpperCase();
      return { tmp: out, ext: AUDIO[kind].ext, label };
    }
    if (files.length === 2) {
      await mux(await files[0].handle.getFile(), await files[1].handle.getFile(), out.handle, { tags, signal, onProgress: prog });
    } else {
      const input = await open(files[0]);
      try { await toMp4(input, out.handle, { tags, signal, onProgress: prog }); } finally { input.dispose(); }
    }
    temps.shift(); // keep the result
    return { tmp: out, ext: "mp4" };
  } finally {
    for (const t of temps) await removeTemp(t.name);
  }
}

// MPEG-DASH (.mpd) for the "other sites" downloader. mediabunny reads HLS but not DASH, so this reads the
// manifest itself, downloads the chosen video and audio representations segment by segment into temp files
// (init segment + media segments = a fragmented MP4 the muxer can read), and hands them to media.js.
// Supported: SegmentTemplate (number / time / timeline), SegmentList, SegmentBase / single-file BaseURL.
// Not supported: live (dynamic) manifests and DRM (Widevine / PlayReady / FairPlay).
import { tempFile, removeTemp } from "./store.js";

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// "PT1H2M3.5S" -> seconds
function isoDuration(s) {
  const m = /^P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?)?$/.exec(s || "");
  if (!m) return null;
  return (+m[3] || 0) * 86400 + (+m[4] || 0) * 3600 + (+m[5] || 0) * 60 + (+m[6] || 0);
}

const kids = (el, name) => [...(el?.children || [])].filter((c) => c.localName === name);
const kid = (el, name) => kids(el, name)[0] || null;
const attr = (el, name) => el?.getAttribute(name) ?? null;

// SegmentTemplate/SegmentList/SegmentBase found on Representation, then AdaptationSet, then Period.
function inherited(chain, name) {
  const found = chain.map((el) => kid(el, name)).filter(Boolean); // nearest first
  if (!found.length) return null;
  const merged = { attrs: {}, el: found[0], timeline: null, init: null };
  for (const el of [...found].reverse()) {
    for (const a of el.attributes) merged.attrs[a.name] = a.value;
    merged.timeline = kid(el, "SegmentTimeline") || merged.timeline;
    merged.init = kid(el, "Initialization") || merged.init;
  }
  merged.lists = found.map((el) => kids(el, "SegmentURL")).find((l) => l.length) || [];
  return merged;
}

const expand = (tpl, vars) => tpl.replace(/\$(\w*)(?:%0(\d+)d)?\$/g, (m, key, width) => {
  if (key === "") return "$";
  if (!(key in vars)) return m;
  const v = String(vars[key]);
  return width ? v.padStart(+width, "0") : v;
});

const resolveUrl = (rel, base) => new URL(rel, base).href;

// -> { variants:[{id,h,w,bandwidth,codecs,rep}], audios:[...], duration, live, drm } without downloading anything.
export function parseMpd(text, mpdUrl) {
  const doc = new DOMParser().parseFromString(text, "application/xml");
  const mpd = doc.documentElement;
  if (!mpd || mpd.localName !== "MPD") throw new Error("not a DASH manifest");
  if (attr(mpd, "type") === "dynamic" && !attr(mpd, "mediaPresentationDuration")) throw new Error("Live streams can't be downloaded");

  const baseOf = (parentBase, el) => {
    const b = kid(el, "BaseURL")?.textContent.trim();
    return b ? resolveUrl(b, parentBase) : parentBase;
  };
  const mpdBase = baseOf(mpdUrl, mpd);
  const total = isoDuration(attr(mpd, "mediaPresentationDuration"));
  const periods = kids(mpd, "Period");
  if (!periods.length) throw new Error("Empty DASH manifest");

  // The longest period is the content; short ones are usually ads or bumpers.
  const periodLen = periods.map((p, i) => {
    const d = isoDuration(attr(p, "duration"));
    if (d != null) return d;
    if (periods.length === 1) return total;
    const start = isoDuration(attr(p, "start")) ?? 0;
    const next = isoDuration(attr(periods[i + 1], "start"));
    return next != null ? next - start : total != null ? total - start : null;
  });
  let pi = 0;
  periodLen.forEach((d, i) => { if ((d || 0) > (periodLen[pi] || 0)) pi = i; });
  const period = periods[pi], duration = periodLen[pi] ?? total;
  const periodBase = baseOf(mpdBase, period);

  const out = { video: [], audio: [], text: [], duration, drm: false };
  const CLEAR = /clearkey|e2719d58-f71a-4ede|1077efec-c0b2/i; // anything else (Widevine, PlayReady, FairPlay...) needs a licence
  for (const as of kids(period, "AdaptationSet")) {
    const asBase = baseOf(periodBase, as);
    const protection = [...kids(as, "ContentProtection")];
    for (const rep of kids(as, "Representation")) {
      const prot = [...protection, ...kids(rep, "ContentProtection")];
      const mime = attr(rep, "mimeType") || attr(as, "mimeType") || "";
      const ctype = attr(as, "contentType") || mime.split("/")[0];
      const codecs = attr(rep, "codecs") || attr(as, "codecs") || "";
      if (ctype === "text" || /vtt|ttml|subrip/i.test(mime)) {
        out.text.push({ id: attr(rep, "id") || "", lang: attr(as, "lang") || "", label: attr(as, "label") || attr(as, "lang") || "",
          mime, bandwidth: 0, w: 0, h: 0, base: baseOf(asBase, rep), chain: [rep, as, period], duration, mpdUrl });
        continue;
      }
      let type = ctype;
      if (!/^(video|audio)$/.test(type)) type = /^(avc|hvc|hev|vp0|vp9|av01)/.test(codecs) ? "video" : /^(mp4a|opus|ac-3|ec-3|flac)/.test(codecs) ? "audio" : "";
      if (!type) continue; // subtitles, thumbnails
      // DRM: encrypted and not with ClearKey -> a licence server is needed.
      const drm = prot.length > 0 && !prot.some((c) => CLEAR.test(attr(c, "schemeIdUri") || ""));
      const chain = [rep, as, period];
      out[type].push({
        id: attr(rep, "id") || "",
        w: +(attr(rep, "width") || attr(as, "width")) || 0,
        h: +(attr(rep, "height") || attr(as, "height")) || 0,
        bandwidth: +attr(rep, "bandwidth") || 0,
        codecs, lang: attr(as, "lang") || "", drm, mime, mpdUrl,
        base: baseOf(asBase, rep),
        chain, duration,
      });
    }
  }
  out.drm = [...out.video, ...out.audio].length > 0 && [...out.video, ...out.audio].every((r) => r.drm);
  out.video = out.video.filter((r) => !r.drm);
  out.audio = out.audio.filter((r) => !r.drm);
  return out;
}

// Ordered list of URLs (init first) for one representation.
export function segmentUrls(r) {
  const vars = { RepresentationID: r.id, Bandwidth: r.bandwidth };
  const tpl = inherited(r.chain, "SegmentTemplate");
  const list = inherited(r.chain, "SegmentList");
  const urls = [];
  const url = (rel, v = vars) => resolveUrl(expand(rel, v), r.base);

  if (tpl?.attrs.media) {
    const a = tpl.attrs;
    const ts = +a.timescale || 1;
    if (a.initialization) urls.push(url(a.initialization));
    const start = a.startNumber != null ? +a.startNumber : 1;
    if (tpl.timeline) {
      let num = start, t = 0;
      for (const s of kids(tpl.timeline, "S")) {
        if (s.getAttribute("t") != null) t = +s.getAttribute("t");
        const d = +s.getAttribute("d");
        let rep = +(s.getAttribute("r") || 0);
        if (rep < 0) rep = r.duration ? Math.max(0, Math.ceil((r.duration * ts - t) / d) - 1) : 0;
        for (let i = 0; i <= rep; i++) {
          urls.push(url(a.media, { ...vars, Number: num++, Time: t }));
          t += d;
        }
      }
    } else {
      const d = +a.duration;
      if (!d || !r.duration) throw new Error("Can't work out this stream's segments");
      const count = Math.ceil(r.duration / (d / ts));
      for (let i = 0; i < count; i++) urls.push(url(a.media, { ...vars, Number: start + i, Time: i * d }));
    }
    return urls;
  }
  if (list?.lists.length) {
    const init = list.init;
    if (init) urls.push(resolveUrl(attr(init, "sourceURL") || "", r.base));
    for (const s of list.lists) urls.push(resolveUrl(attr(s, "media") || "", r.base));
    return urls;
  }
  // SegmentBase or no segment info at all: the BaseURL is the whole (indexed) file.
  return [r.base];
}

// How many 0-height/width reps vs real; picks the video rep for `quality` (short side), not above it.
export function pickVideo(reps, quality) {
  if (!reps.length) return null;
  const side = (r) => Math.min(r.w || 1e9, r.h || 1e9);
  const sorted = [...reps].sort((a, b) => side(b) - side(a) || b.bandwidth - a.bandwidth);
  // prefer H.264 (plays everywhere) at the chosen height unless only another codec is offered
  const fits = quality ? sorted.filter((r) => side(r) <= quality) : sorted;
  const pool = fits.length ? fits : [sorted.at(-1)];
  const top = side(pool[0]);
  const same = pool.filter((r) => side(r) === top);
  return same.find((r) => /^avc/.test(r.codecs)) || same[0];
}
// Best audio; `lang` (from audioGroups) limits it to one language.
export const pickAudio = (reps, lang) => {
  const pool = lang ? reps.filter((r) => (r.lang || r.id) === lang) : reps;
  return [...(pool.length ? pool : reps)].sort((a, b) => b.bandwidth - a.bandwidth)[0] || null;
};
// Languages / tracks on offer: [{ id, label }], one per language.
export const audioGroups = (reps) => {
  const seen = new Map();
  for (const r of reps) { const k = r.lang || r.id; if (!seen.has(k)) seen.set(k, { id: k, label: r.lang || `Track ${seen.size + 1}` }); }
  return [...seen.values()];
};

// Some sites sign the manifest URL (?token=...) and expect every segment request to carry the same query, but
// the manifest's segment URLs don't repeat it. Try the URL as given; if the server refuses it, retry with the
// manifest's query added (same host only).
const withQuery = (url, mpdUrl) => {
  try {
    const u = new URL(url), m = new URL(mpdUrl);
    if (!m.search || u.search || u.host !== m.host) return null;
    u.search = m.search;
    return u.href;
  } catch { return null; }
};

// Retries: rate limits (429), server errors (5xx) and dropped connections are retried many times with a growing
// pause (the server's Retry-After if it sends one), because a long download hits one of these sooner or later.
// Refusals (401/403/404/410) are not transient: try the manifest's query once, then give up.
const MAX_TRIES = 12;

// Some sites put junk (an image header, padding) in front of each segment so it passes as a picture.
// Cut to where the real media starts: an MP4 box, a WebM header, or MPEG-TS sync bytes.
const BOXES = new Set(["ftyp", "styp", "moof", "moov", "sidx", "emsg", "mdat", "free", "skip", "wide", "prft"]);
const four = (d, i) => String.fromCharCode(d[i], d[i + 1], d[i + 2], d[i + 3]);
export function trimToMedia(d) {
  if (d.length < 16) return d;
  if (BOXES.has(four(d, 4))) return d;
  if (d[0] === 0x1a && d[1] === 0x45 && d[2] === 0xdf && d[3] === 0xa3) return d; // WebM / Matroska
  if (d[0] === 0x47 && d[188] === 0x47) return d; // MPEG-TS
  const lim = Math.min(d.length - 16, 1 << 20);
  for (let i = 4; i < lim; i++) {
    const c = d[i];
    if ((c === 0x66 || c === 0x73 || c === 0x6d) && ["ftyp", "styp", "moof"].includes(four(d, i))) return d.subarray(i - 4);
    if (c === 0x47 && d[i + 188] === 0x47 && d[i + 376] === 0x47) return d.subarray(i);
  }
  return d;
}
const retryAfter = (r) => {
  const v = r.headers.get("retry-after");
  if (!v) return 0;
  const n = Number(v);
  return Number.isFinite(n) ? n * 1000 : Math.max(0, Date.parse(v) - Date.now()) || 0;
};

export async function fetchSegment(url, signal, mpdUrl, { trim = true } = {}) {
  let err, alt = null, useAlt = false;
  for (let attempt = 0; attempt < MAX_TRIES; attempt++) {
    if (signal?.aborted) throw signal.reason;
    const target = useAlt && alt ? alt : url;
    let wait = Math.min(15000, 400 * 2 ** attempt); // 0.4s, 0.8s, 1.6s ... 15s
    try {
      const r = await fetch(target, { credentials: "include", signal });
      if (r.ok) {
        const data = new Uint8Array(await r.arrayBuffer());
        // A block / error / login page answered with status 200 is not a segment; retrying won't change it.
        if (/text\/html|json/i.test(r.headers.get("content-type") || "") || (data.length < 4096 && data[0] === 0x3c)) {
          throw Object.assign(new Error(`the server sent a web page instead of video (${new URL(target).hostname})`), { final: true });
        }
        return trim ? trimToMedia(data) : data;
      }
      err = new Error(`HTTP ${r.status} from ${new URL(target).hostname}`);
      if ([401, 403, 404, 410].includes(r.status)) {
        alt ??= withQuery(url, mpdUrl);
        if (alt && !useAlt) { useAlt = true; continue; }
        break;
      }
      if (r.status === 429 || r.status === 503) wait = Math.min(60000, Math.max(wait, retryAfter(r)));
    } catch (e) {
      if (signal?.aborted) throw signal.reason;
      err = e;
      if (e.final) break;
      // otherwise a dropped connection / timeout: retry
    }
    await sleep(wait * (0.75 + Math.random() * 0.5)); // jitter, so parallel segments don't retry in lockstep
  }
  throw new Error(`Segment failed after retries (${err?.message || err})`);
}

// Downloads `urls` in order (several at once) into a new temp file -> { name, handle }.
// transform(bytes, index) may rewrite a segment (decrypt...) before it is written.
export async function fetchInOrder(urls, { signal, onSegment, mpdUrl, trim = true, transform, ahead = 6 }) {
  const tmp = await tempFile("mp4");
  const w = await tmp.handle.createWritable();
  try {
    const pending = new Map();
    const start = (i) => {
      if (i >= urls.length || pending.has(i)) return;
      const p = fetchSegment(urls[i], signal, mpdUrl, { trim });
      p.catch(() => {}); // surfaced when awaited in order
      pending.set(i, p);
    };
    for (let i = 0; i < Math.min(ahead, urls.length); i++) start(i);
    for (let i = 0; i < urls.length; i++) {
      let data = await pending.get(i);
      pending.delete(i);
      start(i + ahead);
      if (transform) data = await transform(data, i);
      await w.write(data);
      onSegment?.(1 / urls.length);
    }
    await w.close();
  } catch (e) {
    await w.abort().catch(() => {});
    await removeTemp(tmp.name);
    throw e;
  }
  return tmp;
}

// Every segment of a DASH representation, in order.
export function fetchRepresentation(r, { signal, onSegment }) {
  return fetchInOrder(segmentUrls(r), { signal, onSegment, mpdUrl: r.mpdUrl });
}

// Playlists / manifests as the page itself received them (page-sniffer.js -> background.js -> here).
// Some CDNs hand out links that work once, or only for the request the player made; fetching the same
// link again gets a 404/403. Anything the page already downloaded is answered from this copy instead.
export const bodies = new Map(); // url -> text

export function setBodies(obj) {
  for (const [url, text] of Object.entries(obj || {})) {
    if (typeof text === "string") bodies.set(url, text);
  }
  while (bodies.size > 60) bodies.delete(bodies.keys().next().value);
}

const typeOf = (text) => /^\s*#EXTM3U/.test(text.slice(0, 64)) ? "application/vnd.apple.mpegurl" : "application/dash+xml";

// fetch() that answers from the copies when it has one (honouring Range, which mediabunny always sends).
export function cachedFetch(input, init) {
  const url = typeof input === "string" ? input : input?.url;
  if (!bodies.has(url)) return fetch(input, init);
  const bytes = new TextEncoder().encode(bodies.get(url));
  const headers = { "content-type": typeOf(bodies.get(url)) };
  const range = /^bytes=(\d+)-(\d*)$/.exec(new Headers(init?.headers).get("range") || "");
  if (range) {
    const from = Number(range[1]);
    if (from >= bytes.length) return Promise.resolve(new Response(null, { status: 416, headers: { "content-range": `bytes */${bytes.length}` } }));
    const to = Math.min(range[2] === "" ? bytes.length - 1 : Number(range[2]), bytes.length - 1);
    return Promise.resolve(new Response(bytes.slice(from, to + 1), {
      status: 206, headers: { ...headers, "content-range": `bytes ${from}-${to}/${bytes.length}` },
    }));
  }
  return Promise.resolve(new Response(bytes, { status: 200, headers }));
}

// Text of a playlist: the page's copy, else fetched.
export async function readText(url, fetchText) {
  return bodies.has(url) ? bodies.get(url) : fetchText(url);
}

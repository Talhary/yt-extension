package com.ytdl.mobile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * MPEG-DASH (.mpd): reads the manifest and lists segment URLs. Supports SegmentTemplate (number / time /
 * timeline), SegmentList and single-file BaseURL. Not supported: live manifests and DRM.
 */
final class Dash {
    private Dash() {}

    static final class Rep {
        String id = "", mime = "", codecs = "", lang = "", base, mpdUrl;
        int w, h;
        long bandwidth;
        double duration;
        List<Element> chain;
        int side() { return Math.min(w == 0 ? 100000 : w, h == 0 ? 100000 : h); }
    }

    static final class Mpd {
        double duration;
        final List<Rep> video = new ArrayList<>(), audio = new ArrayList<>(), text = new ArrayList<>();
    }

    private static List<Element> kids(Element el, String name) {
        List<Element> out = new ArrayList<>();
        if (el == null) return out;
        NodeList nl = el.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && name.equals(localName(n))) out.add((Element) n);
        }
        return out;
    }

    private static String localName(Node n) {
        String ln = n.getLocalName();
        if (ln == null) { ln = n.getNodeName(); int c = ln.indexOf(':'); if (c >= 0) ln = ln.substring(c + 1); }
        return ln;
    }

    private static Element kid(Element el, String name) { List<Element> k = kids(el, name); return k.isEmpty() ? null : k.get(0); }
    private static String attr(Element el, String name) {
        if (el == null || !el.hasAttribute(name)) return null;
        return el.getAttribute(name);
    }

    static double isoDuration(String s) {
        if (s == null) return -1;
        Matcher m = Pattern.compile("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?)?$").matcher(s);
        if (!m.matches()) return -1;
        double d = 0;
        if (m.group(3) != null) d += Double.parseDouble(m.group(3)) * 86400;
        if (m.group(4) != null) d += Double.parseDouble(m.group(4)) * 3600;
        if (m.group(5) != null) d += Double.parseDouble(m.group(5)) * 60;
        if (m.group(6) != null) d += Double.parseDouble(m.group(6));
        return d;
    }

    private static String baseOf(String parent, Element el) {
        Element b = kid(el, "BaseURL");
        if (b == null || b.getTextContent().trim().isEmpty()) return parent;
        return Util.abs(parent, b.getTextContent().trim());
    }

    static Mpd parse(String xml, String mpdUrl) throws IOException {
        Element mpd;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            mpd = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getDocumentElement();
        } catch (Exception e) { throw new IOException("not a DASH manifest"); }
        if (!"MPD".equals(localName(mpd))) throw new IOException("not a DASH manifest");
        double total = isoDuration(attr(mpd, "mediaPresentationDuration"));
        if ("dynamic".equals(attr(mpd, "type")) && total < 0) throw new IOException("Live streams can't be downloaded");
        String mpdBase = baseOf(mpdUrl, mpd);
        List<Element> periods = kids(mpd, "Period");
        if (periods.isEmpty()) throw new IOException("Empty DASH manifest");

        // The longest period is the content; short ones are usually ads or bumpers.
        int pi = 0;
        double[] len = new double[periods.size()];
        for (int i = 0; i < periods.size(); i++) {
            double d = isoDuration(attr(periods.get(i), "duration"));
            if (d < 0) {
                if (periods.size() == 1) d = total;
                else {
                    double start = Math.max(0, isoDuration(attr(periods.get(i), "start")));
                    double next = i + 1 < periods.size() ? isoDuration(attr(periods.get(i + 1), "start")) : -1;
                    d = next >= 0 ? next - start : total >= 0 ? total - start : -1;
                }
            }
            len[i] = d;
            if (d > len[pi]) pi = i;
        }
        Element period = periods.get(pi);
        double duration = len[pi] >= 0 ? len[pi] : Math.max(total, 0);
        String periodBase = baseOf(mpdBase, period);

        Mpd out = new Mpd();
        out.duration = duration;
        int drmReps = 0, allReps = 0;
        for (Element as : kids(period, "AdaptationSet")) {
            String asBase = baseOf(periodBase, as);
            List<Element> asProt = kids(as, "ContentProtection");
            for (Element rep : kids(as, "Representation")) {
                List<Element> prot = new ArrayList<>(asProt);
                prot.addAll(kids(rep, "ContentProtection"));
                String mime = attr(rep, "mimeType") != null ? attr(rep, "mimeType") : attr(as, "mimeType") != null ? attr(as, "mimeType") : "";
                String ctype = attr(as, "contentType") != null ? attr(as, "contentType") : mime.contains("/") ? mime.substring(0, mime.indexOf('/')) : "";
                String codecs = attr(rep, "codecs") != null ? attr(rep, "codecs") : attr(as, "codecs") != null ? attr(as, "codecs") : "";
                Rep r = new Rep();
                r.id = attr(rep, "id") == null ? "" : attr(rep, "id");
                r.mime = mime; r.codecs = codecs;
                r.lang = attr(as, "lang") == null ? "" : attr(as, "lang");
                r.w = intAttr(rep, as, "width"); r.h = intAttr(rep, as, "height");
                try { r.bandwidth = Long.parseLong(attr(rep, "bandwidth")); } catch (Exception ignored) {}
                r.base = baseOf(asBase, rep);
                r.chain = new ArrayList<>();
                r.chain.add(rep); r.chain.add(as); r.chain.add(period);
                r.duration = duration;
                r.mpdUrl = mpdUrl;
                if (ctype.equals("text") || mime.matches("(?i).*(vtt|ttml|subrip).*")) { out.text.add(r); continue; }
                String type = ctype;
                if (!type.equals("video") && !type.equals("audio")) {
                    type = codecs.matches("^(avc|hvc|hev|vp0|vp9|av01).*") ? "video" : codecs.matches("^(mp4a|opus|ac-3|ec-3|flac).*") ? "audio" : "";
                }
                if (type.isEmpty()) continue;
                allReps++;
                boolean clear = false;
                for (Element c : prot) if (String.valueOf(attr(c, "schemeIdUri")).toLowerCase().matches(".*(clearkey|e2719d58-f71a-4ede|1077efec-c0b2).*")) clear = true;
                if (!prot.isEmpty() && !clear) { drmReps++; continue; }
                (type.equals("video") ? out.video : out.audio).add(r);
            }
        }
        if (allReps > 0 && drmReps == allReps) throw new IOException("This video is DRM-protected and can't be downloaded");
        if (out.video.isEmpty() && out.audio.isEmpty()) throw new IOException("No playable streams in this manifest");
        return out;
    }

    private static int intAttr(Element rep, Element as, String name) {
        String v = attr(rep, name) != null ? attr(rep, name) : attr(as, name);
        try { return v == null ? 0 : Integer.parseInt(v); } catch (NumberFormatException e) { return 0; }
    }

    // ---- segment lists

    private static final class Inherited {
        final Map<String, String> attrs = new HashMap<>();
        Element timeline, init;
        List<Element> urls = new ArrayList<>();
    }

    private static Inherited inherited(List<Element> chain, String name) {
        List<Element> found = new ArrayList<>();
        for (Element e : chain) { Element k = kid(e, name); if (k != null) found.add(k); }
        if (found.isEmpty()) return null;
        Inherited in = new Inherited();
        List<Element> rev = new ArrayList<>(found);
        Collections.reverse(rev);
        for (Element el : rev) { // farthest first, so the nearest wins
            for (int i = 0; i < el.getAttributes().getLength(); i++) in.attrs.put(el.getAttributes().item(i).getNodeName(), el.getAttributes().item(i).getNodeValue());
            if (kid(el, "SegmentTimeline") != null) in.timeline = kid(el, "SegmentTimeline");
            if (kid(el, "Initialization") != null) in.init = kid(el, "Initialization");
        }
        for (Element el : found) { List<Element> l = kids(el, "SegmentURL"); if (!l.isEmpty()) { in.urls = l; break; } }
        return in;
    }

    private static String expand(String tpl, Map<String, String> vars) {
        Matcher m = Pattern.compile("\\$(\\w*)(?:%0(\\d+)d)?\\$").matcher(tpl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1), rep;
            if (key.isEmpty()) rep = "$";
            else if (!vars.containsKey(key)) rep = m.group(0);
            else {
                rep = vars.get(key);
                if (m.group(2) != null) { StringBuilder p = new StringBuilder(rep); while (p.length() < Integer.parseInt(m.group(2))) p.insert(0, '0'); rep = p.toString(); }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Ordered URLs (init first) for one representation. */
    static List<String> segmentUrls(Rep r) throws IOException {
        Map<String, String> vars = new HashMap<>();
        vars.put("RepresentationID", r.id);
        vars.put("Bandwidth", String.valueOf(r.bandwidth));
        List<String> urls = new ArrayList<>();
        Inherited tpl = inherited(r.chain, "SegmentTemplate");
        Inherited list = inherited(r.chain, "SegmentList");
        if (tpl != null && tpl.attrs.containsKey("media")) {
            Map<String, String> a = tpl.attrs;
            double ts = a.containsKey("timescale") ? Double.parseDouble(a.get("timescale")) : 1;
            if (a.containsKey("initialization")) urls.add(Util.abs(r.base, expand(a.get("initialization"), vars)));
            long start = a.containsKey("startNumber") ? Long.parseLong(a.get("startNumber")) : 1;
            if (tpl.timeline != null) {
                long num = start, t = 0;
                for (Element s : kids(tpl.timeline, "S")) {
                    if (s.hasAttribute("t")) t = Long.parseLong(s.getAttribute("t"));
                    long d = Long.parseLong(s.getAttribute("d"));
                    long rep = s.hasAttribute("r") ? Long.parseLong(s.getAttribute("r")) : 0;
                    if (rep < 0) rep = r.duration > 0 ? Math.max(0, (long) Math.ceil((r.duration * ts - t) / d) - 1) : 0;
                    for (long i = 0; i <= rep; i++) {
                        Map<String, String> v = new HashMap<>(vars);
                        v.put("Number", String.valueOf(num++));
                        v.put("Time", String.valueOf(t));
                        urls.add(Util.abs(r.base, expand(a.get("media"), v)));
                        t += d;
                    }
                }
            } else {
                double d = a.containsKey("duration") ? Double.parseDouble(a.get("duration")) : 0;
                if (d <= 0 || r.duration <= 0) throw new IOException("Can't work out this stream's segments");
                long count = (long) Math.ceil(r.duration / (d / ts));
                for (long i = 0; i < count; i++) {
                    Map<String, String> v = new HashMap<>(vars);
                    v.put("Number", String.valueOf(start + i));
                    v.put("Time", String.valueOf((long) (i * d)));
                    urls.add(Util.abs(r.base, expand(a.get("media"), v)));
                }
            }
            return urls;
        }
        if (list != null && !list.urls.isEmpty()) {
            if (list.init != null) urls.add(Util.abs(r.base, attr(list.init, "sourceURL") == null ? "" : attr(list.init, "sourceURL")));
            for (Element s : list.urls) urls.add(Util.abs(r.base, attr(s, "media") == null ? "" : attr(s, "media")));
            return urls;
        }
        urls.add(r.base); // SegmentBase or no segment info: the BaseURL is the whole (indexed) file
        return urls;
    }

    /** Video rep for `quality` (short side): best not above it, else the smallest. 0 = best. */
    static Rep pickVideo(List<Rep> reps, int quality) {
        if (reps.isEmpty()) return null;
        List<Rep> sorted = new ArrayList<>(reps);
        Collections.sort(sorted, (a, b) -> a.side() != b.side() ? Integer.compare(b.side(), a.side()) : Long.compare(b.bandwidth, a.bandwidth));
        List<Rep> fits = new ArrayList<>();
        for (Rep r : sorted) if (quality == 0 || r.side() <= quality) fits.add(r);
        if (fits.isEmpty()) fits.add(sorted.get(sorted.size() - 1));
        int top = fits.get(0).side();
        Rep first = null;
        for (Rep r : fits) if (r.side() == top) { if (first == null) first = r; if (r.codecs.startsWith("avc")) return r; }
        return first;
    }

    static Rep pickAudio(List<Rep> reps) {
        Rep best = null;
        for (Rep r : reps) if (best == null || r.bandwidth > best.bandwidth) best = r;
        return best;
    }
}

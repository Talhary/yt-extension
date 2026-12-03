package com.ytdl.mobile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Ad / tracker blocking from public filter lists (EasyList, uBlock filters...): the same lists uBlock Origin Lite
 * is built from. Network rules (||domain^, /path, $third-party, $script, domain=...), exceptions (@@) and simple
 * element hiding (##.ad). Pure Java so it can be tested on a PC. Rules with options it can't honour are skipped
 * rather than applied loosely, so a page is never broken by a rule it doesn't understand.
 */
public final class Adblock {
    // request types (bit flags)
    public static final int SCRIPT = 1, IMAGE = 2, STYLE = 4, XHR = 8, SUBFRAME = 16, MEDIA = 32, FONT = 64, OTHER = 128, PING = 256;
    private static final int ALL_TYPES = SCRIPT | IMAGE | STYLE | XHR | SUBFRAME | MEDIA | FONT | OTHER | PING;

    private static final class Rule {
        String pattern;            // as written (without options)
        boolean hostAnchor, startAnchor, endAnchor, important;
        int types, notTypes;       // allowed / forbidden request types (0 = no restriction)
        int party;                 // 0 any, 1 third-party only, 2 first-party only
        String[] domains, notDomains;
        private Pattern re;

        Pattern regex() {
            if (re == null) {
                StringBuilder sb = new StringBuilder();
                if (hostAnchor) sb.append("^[a-z][a-z0-9+.-]*://(?:[^/?#]*\\.)?");
                else if (startAnchor) sb.append('^');
                for (int i = 0; i < pattern.length(); i++) {
                    char c = pattern.charAt(i);
                    if (c == '*') sb.append(".*");
                    else if (c == '^') sb.append("(?:[^a-zA-Z0-9_.%-]|$)");
                    else sb.append(Pattern.quote(String.valueOf(c)));
                }
                if (endAnchor) sb.append('$');
                re = Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
            }
            return re;
        }

        boolean matches(String url, int type, boolean thirdParty, String pageHost) {
            if (party == 1 && !thirdParty) return false;
            if (party == 2 && thirdParty) return false;
            if (types != 0 && (type == 0 || (types & type) == 0)) return false;
            if (notTypes != 0 && type != 0 && (notTypes & type) != 0) return false;
            if ((domains != null || notDomains != null)) {
                if (pageHost == null) return false;
                if (notDomains != null) for (String d : notDomains) if (hostIn(pageHost, d)) return false;
                if (domains != null) { boolean ok = false; for (String d : domains) if (hostIn(pageHost, d)) ok = true; if (!ok) return false; }
            }
            return regex().matcher(url).find();
        }
    }

    /** Rules indexed for fast lookup: by anchored host, by a token of the pattern, or kept in a short generic list. */
    private static final class Index {
        final Map<String, List<Rule>> byHost = new HashMap<>();
        final Map<String, List<Rule>> byToken = new HashMap<>();
        final List<Rule> generic = new ArrayList<>();
        int count;

        void add(Rule r) {
            count++;
            if (r.hostAnchor) {
                int end = 0;
                while (end < r.pattern.length() && "^/*|$:?".indexOf(r.pattern.charAt(end)) < 0) end++;
                String host = r.pattern.substring(0, end).toLowerCase(Locale.ROOT);
                if (!host.isEmpty()) { put(byHost, host, r); return; }
            }
            String tok = token(r);
            if (tok != null) put(byToken, tok, r); else generic.add(r);
        }

        private static void put(Map<String, List<Rule>> m, String k, Rule r) {
            List<Rule> l = m.get(k);
            if (l == null) { l = new ArrayList<>(2); m.put(k, l); }
            l.add(r);
        }

        /** Longest run of letters/digits that is a whole word in any URL the pattern can match. */
        private static String token(Rule r) {
            String p = r.pattern.toLowerCase(Locale.ROOT);
            String best = null;
            int i = 0;
            while (i < p.length()) {
                if (!isTok(p.charAt(i))) { i++; continue; }
                int j = i;
                while (j < p.length() && isTok(p.charAt(j))) j++;
                boolean leftOk = i > 0 ? p.charAt(i - 1) != '*' : (r.startAnchor || r.hostAnchor);
                boolean rightOk = j < p.length() ? p.charAt(j) != '*' : r.endAnchor;
                if (leftOk && rightOk && j - i >= 3 && (best == null || j - i > best.length())) best = p.substring(i, j);
                i = j;
            }
            return best;
        }

        Rule find(String url, String host, int type, boolean thirdParty, String pageHost, Set<String> urlTokens, boolean importantOnly) {
            for (String h = host; h != null; h = parent(h)) {
                List<Rule> l = byHost.get(h);
                if (l != null) for (Rule r : l) if ((!importantOnly || r.important) && r.matches(url, type, thirdParty, pageHost)) return r;
            }
            for (String t : urlTokens) {
                List<Rule> l = byToken.get(t);
                if (l != null) for (Rule r : l) if ((!importantOnly || r.important) && r.matches(url, type, thirdParty, pageHost)) return r;
            }
            for (Rule r : generic) if ((!importantOnly || r.important) && r.matches(url, type, thirdParty, pageHost)) return r;
            return null;
        }
    }

    private static boolean isTok(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'); }

    static String parent(String host) {
        int i = host.indexOf('.');
        if (i < 0) return null;
        String p = host.substring(i + 1);
        return p.indexOf('.') < 0 ? null : p; // never down to a bare TLD
    }

    private static boolean hostIn(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    // ------------------------------------------------------------------ the engine

    private final Index blocks = new Index(), allows = new Index();
    private final Map<String, List<String>> cosmeticByDomain = new HashMap<>();
    private final List<String> cosmeticGeneric = new ArrayList<>();
    private static final int MAX_GENERIC_COSMETIC = 5000;

    public int ruleCount() { return blocks.count + allows.count; }
    public int cosmeticCount() { return cosmeticGeneric.size(); }

    /** Reads one filter list (ABP / uBlock syntax, or a hosts file). */
    public void load(Reader in) throws IOException {
        BufferedReader br = new BufferedReader(in, 64 * 1024);
        String line;
        while ((line = br.readLine()) != null) addLine(line);
    }

    private static final Pattern HOSTS = Pattern.compile("^(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1)\\s+([a-z0-9._-]+)\\s*(?:#.*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIMPLE_SELECTOR = Pattern.compile("^[A-Za-z0-9_.#\\[\\]=\"'~*^$|\\-]{2,80}$");

    void addLine(String raw) {
        String line = raw.trim();
        if (line.isEmpty() || line.charAt(0) == '!' || line.charAt(0) == '[') return;
        java.util.regex.Matcher hm = HOSTS.matcher(line);
        if (hm.matches()) {
            String h = hm.group(1).toLowerCase(Locale.ROOT);
            if (!h.equals("localhost") && !h.equals("0.0.0.0") && h.contains(".")) { Rule r = new Rule(); r.pattern = h + "^"; r.hostAnchor = true; r.types = 0; blocks.add(r); }
            return;
        }
        int cos = line.indexOf("##");
        if (cos >= 0) { cosmetic(line.substring(0, cos), line.substring(cos + 2)); return; }
        if (line.contains("#@#") || line.contains("#?#") || line.contains("#$#") || line.contains("#%#") || line.contains("#@$#")) return;
        network(line);
    }

    private void cosmetic(String domains, String sel) {
        sel = sel.trim();
        if (sel.isEmpty() || sel.startsWith("+js(") || sel.contains(":has") || sel.contains(":-abp-") || sel.contains(":xpath")
                || sel.contains(":style(") || sel.contains(":matches-") || sel.contains(":not(") || sel.contains(":upward") || sel.contains(":remove")
                || sel.contains(":contains") || sel.contains(":watch") || sel.contains(":min-text") || sel.contains(":others") || sel.contains("{")) return;
        if (domains.isEmpty()) {
            if (cosmeticGeneric.size() < MAX_GENERIC_COSMETIC && SIMPLE_SELECTOR.matcher(sel).matches() && (sel.charAt(0) == '.' || sel.charAt(0) == '#')) cosmeticGeneric.add(sel);
            return;
        }
        for (String d : domains.split(",")) {
            d = d.trim().toLowerCase(Locale.ROOT);
            if (d.isEmpty() || d.startsWith("~") || d.contains("*") || d.contains("/")) continue; // exclusions / patterns: not supported
            List<String> l = cosmeticByDomain.get(d);
            if (l == null) { l = new ArrayList<>(); cosmeticByDomain.put(d, l); }
            if (l.size() < 400) l.add(sel);
        }
    }

    private void network(String line) {
        boolean exception = line.startsWith("@@");
        if (exception) line = line.substring(2);
        String opts = null;
        int dollar = line.lastIndexOf('$');
        if (dollar >= 0 && !(line.startsWith("/") && line.endsWith("/"))) {
            opts = line.substring(dollar + 1);
            line = line.substring(0, dollar);
        }
        if (line.isEmpty() || (line.startsWith("/") && line.endsWith("/") && line.length() > 1)) return; // regex rules: skipped
        Rule r = new Rule();
        if (line.startsWith("||")) { r.hostAnchor = true; line = line.substring(2); }
        else if (line.startsWith("|")) { r.startAnchor = true; line = line.substring(1); }
        if (line.endsWith("|")) { r.endAnchor = true; line = line.substring(0, line.length() - 1); }
        if (line.isEmpty() || line.equals("*")) return; // would match everything
        r.pattern = line;
        if (opts != null && !parseOptions(r, opts)) return;
        (exception ? allows : blocks).add(r);
    }

    private static boolean parseOptions(Rule r, String opts) {
        for (String o : opts.split(",")) {
            o = o.trim().toLowerCase(Locale.ROOT);
            if (o.isEmpty()) continue;
            boolean neg = o.startsWith("~");
            String k = neg ? o.substring(1) : o;
            int t = type(k);
            if (t != 0) { if (neg) r.notTypes |= t; else r.types |= t; continue; }
            switch (k) {
                case "third-party": case "3p": r.party = neg ? 2 : 1; break;
                case "first-party": case "1p": r.party = neg ? 1 : 2; break;
                case "important": r.important = true; break;
                case "match-case": case "all": break;
                default:
                    if (o.startsWith("domain=")) {
                        List<String> in = new ArrayList<>(), out = new ArrayList<>();
                        for (String d : o.substring(7).split("\\|")) { if (d.startsWith("~")) out.add(d.substring(1)); else if (!d.isEmpty()) in.add(d); }
                        if (!in.isEmpty()) r.domains = in.toArray(new String[0]);
                        if (!out.isEmpty()) r.notDomains = out.toArray(new String[0]);
                    } else {
                        return false; // csp, redirect, removeparam, popup, badfilter, document...: not supported, skip the whole rule
                    }
            }
        }
        return true;
    }

    private static int type(String k) {
        switch (k) {
            case "script": return SCRIPT;
            case "image": return IMAGE;
            case "stylesheet": case "css": return STYLE;
            case "xmlhttprequest": case "xhr": return XHR;
            case "subdocument": case "frame": return SUBFRAME;
            case "media": return MEDIA;
            case "font": return FONT;
            case "ping": return PING;
            case "other": case "object": case "websocket": return OTHER;
            default: return 0;
        }
    }

    // ------------------------------------------------------------------ matching

    private static String hostOf(String url) {
        int s = url.indexOf("://");
        if (s < 0) return null;
        int e = s + 3;
        while (e < url.length() && "/?#:".indexOf(url.charAt(e)) < 0) e++;
        int at = url.lastIndexOf('@', e);
        return url.substring(at > s ? at + 1 : s + 3, e).toLowerCase(Locale.ROOT);
    }

    /** Registrable-ish domain: last two labels (three for co.uk-style names). */
    static String site(String host) {
        if (host == null) return "";
        String[] p = host.split("\\.");
        if (p.length <= 2) return host;
        String a = p[p.length - 2], b = p[p.length - 1];
        boolean second = b.length() == 2 && (a.equals("co") || a.equals("com") || a.equals("org") || a.equals("net") || a.equals("gov") || a.equals("ac") || a.equals("edu"));
        return second ? p[p.length - 3] + "." + a + "." + b : a + "." + b;
    }

    /** Should this request be blocked? type: SCRIPT | IMAGE... or 0 if unknown. pageUrl: the top page. */
    public boolean blocks(String url, int type, String pageUrl) {
        String host = hostOf(url);
        if (host == null) return false;
        String pageHost = pageUrl == null ? null : hostOf(pageUrl);
        boolean third = pageHost != null && !site(pageHost).equals(site(host));
        Set<String> tokens = tokens(url);
        Rule b = blocks.find(url, host, type, third, pageHost, tokens, false);
        if (b == null) return false;
        if (b.important) return true;
        return allows.find(url, host, type, third, pageHost, tokens, false) == null;
    }

    private static Set<String> tokens(String url) {
        Set<String> out = new HashSet<>();
        String u = url.toLowerCase(Locale.ROOT);
        int i = 0;
        while (i < u.length()) {
            if (!isTok(u.charAt(i))) { i++; continue; }
            int j = i;
            while (j < u.length() && isTok(u.charAt(j))) j++;
            if (j - i >= 3) out.add(u.substring(i, j));
            i = j;
        }
        return out;
    }

    /** CSS hiding the ad elements on this host (one rule per selector, so a bad selector can't spoil the rest). */
    public String cosmeticCss(String host) {
        StringBuilder sb = new StringBuilder();
        if (host != null) {
            for (String h = host.toLowerCase(Locale.ROOT); h != null; h = parent(h)) {
                List<String> l = cosmeticByDomain.get(h);
                if (l != null) for (String s : l) sb.append(s).append("{display:none!important}");
            }
        }
        for (String s : cosmeticGeneric) sb.append(s).append("{display:none!important}");
        return sb.toString();
    }
}

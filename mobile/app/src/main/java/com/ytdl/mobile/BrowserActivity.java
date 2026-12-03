package com.ytdl.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.InputType;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Opens the pasted link in a browser view and watches everything the page loads (at the network level, which a
 * browser extension can't do), plus what the page's own scripts see. Tap the download button to pick a stream.
 */
public class BrowserActivity extends Activity {
    private WebView web;
    private TextView titleView, streamsBtn;
    private final Stream.Store store = new Stream.Store();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private String sniffer = "";
    private volatile String topUrl = ""; // the page being shown (read from the network thread)

    // "auto" mode (the link came from another app): play the page, wait for the streams to settle, then open the
    // streams dialog, or go straight to the quality choice when there is exactly one.
    private boolean auto, autoFired, nudged;
    private long autoStart, lastChange;
    private int lastCount;
    private TextView hint;
    private static final long SETTLE_MS = 2500, AUTO_WINDOW_MS = 60_000;
    private static final String NUDGE_JS = "(function(){try{document.querySelectorAll('video').forEach(function(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){})});"
            + "var b=document.querySelector('.vjs-big-play-button,.jw-icon-playback,.jw-display-icon-container,.plyr__control--overlaid,.ytp-large-play-button,[aria-label=\"Play\"],[title=\"Play\"],button[class*=\"play\" i]');"
            + "if(b)b.click()}catch(e){}})()";

    private static final Pattern SEGMENT = Pattern.compile("\\.(ts|m4s|aac|m4f|cmfv|cmfa)(?:$|[?#])|[?&](bytestart|range)=|/(seg|segment|frag|chunk)[-_/]?\\d", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS = Pattern.compile("\\.m3u8(?:$|[/?#&])|[?&]format=m3u8", Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH = Pattern.compile("\\.mpd(?:$|[/?#&])", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE = Pattern.compile("\\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|ogg|opus|flac|wav)(?:$|[?#])", Pattern.CASE_INSENSITIVE);

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Http.cookies = url -> CookieManager.getInstance().getCookie(url);
        try (InputStream in = getAssets().open("sniffer.js")) { sniffer = new String(Http.readAll(in), "UTF-8"); } catch (Exception ignored) {}

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F0F10"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));
        TextView close = bar(" ✕ ", false);
        close.setOnClickListener(v -> finish());
        titleView = new TextView(this);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(14);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setPadding(dp(8), 0, dp(8), 0);
        streamsBtn = bar("⬇ 0", true);
        streamsBtn.setOnClickListener(v -> showStreams());
        bar.addView(close);
        bar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(streamsBtn);
        root.addView(bar);

        hint = new TextView(this);
        hint.setTextColor(Color.parseColor("#9AC2FF"));
        hint.setTextSize(12);
        hint.setPadding(dp(14), 0, dp(14), dp(6));
        hint.setVisibility(View.GONE);
        root.addView(hint);

        web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setSupportMultipleWindows(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new Bridge(), "YTDL");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView v, String t) { titleView.setText(t); }
            @Override public boolean onCreateWindow(WebView v, boolean dialog, boolean user, android.os.Message m) { return false; } // no popups
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String url = r.getUrl().toString();
                // Ads and trackers: answer with nothing (never the page itself), and don't list them as videos.
                if (!r.isForMainFrame() && BlockEngine.blocks(url, typeOf(r), topUrl)) {
                    return new WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
                }
                seen(url, r.getRequestHeaders());
                return null; // let the page load normally
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String sc = r.getUrl().getScheme();
                return sc == null || !(sc.equals("http") || sc.equals("https")); // ignore app links (intent://, market://...)
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap fav) { topUrl = url; v.evaluateJavascript(sniffer, null); }
            @Override public void onPageCommitVisible(WebView v, String url) { v.evaluateJavascript(sniffer, null); hide(v, url); }
            @Override public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(sniffer, null);
                v.evaluateJavascript("window.__ytdlScan && __ytdlScan()", null);
                hide(v, url);
                if (auto && !autoFired && !nudged) { // start the player: many pages only load the stream once it plays
                    nudged = true;
                    ui.postDelayed(() -> { if (web != null) web.evaluateJavascript(NUDGE_JS, null); }, 1500);
                }
            }
        });

        auto = getIntent().getBooleanExtra("auto", false);
        autoStart = System.currentTimeMillis();
        if (auto) { hint.setText("Looking for the video… (you can also tap ⬇ any time)"); hint.setVisibility(View.VISIBLE); }
        String url = getIntent().getStringExtra("url");
        titleView.setText(url);
        if (url != null) web.loadUrl(url);
        tick();
    }

    /** Hides the empty boxes ads leave behind (element-hiding rules for this site). */
    private void hide(WebView v, String url) {
        String css = BlockEngine.css(Http.host(url));
        if (css.isEmpty()) return;
        v.evaluateJavascript("(function(){var id='ytdl-hide',s=document.getElementById(id);if(s)return;s=document.createElement('style');s.id=id;s.textContent="
                + JSONObject.quote(css) + ";(document.head||document.documentElement).appendChild(s)})()", null);
    }

    /** Best guess of what a request is for (the browser view doesn't say), so type-specific rules apply correctly. */
    private static int typeOf(WebResourceRequest r) {
        Map<String, String> h = r.getRequestHeaders();
        String xr = h.get("X-Requested-With"), accept = h.get("Accept");
        if ("XMLHttpRequest".equalsIgnoreCase(xr)) return Adblock.XHR;
        String path = r.getUrl().getPath() == null ? "" : r.getUrl().getPath().toLowerCase();
        if (path.endsWith(".js") || path.endsWith(".mjs")) return Adblock.SCRIPT;
        if (path.endsWith(".css")) return Adblock.STYLE;
        if (path.matches(".*\\.(png|jpe?g|gif|webp|svg|ico|avif|bmp)$")) return Adblock.IMAGE;
        if (path.matches(".*\\.(woff2?|ttf|otf|eot)$")) return Adblock.FONT;
        if (path.matches(".*\\.(mp4|webm|m3u8|mpd|mp3|m4a|ogg)$")) return Adblock.MEDIA;
        if (accept != null) {
            if (accept.contains("text/css")) return Adblock.STYLE;
            if (accept.startsWith("image/")) return Adblock.IMAGE;
            if (accept.contains("text/html")) return Adblock.SUBFRAME;
        }
        return 0; // unknown: only rules that don't care about the type apply
    }

    private TextView bar(String text, boolean primary) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(Color.parseColor(primary ? "#2F7BFF" : "#232326"));
        t.setBackground(g);
        return t;
    }

    private void tick() {
        streamsBtn.setText("⬇ " + store.count());
        if (auto && !autoFired) autoStep();
        ui.postDelayed(this::tick, 700);
    }

    /** Waits until streams have stopped appearing, then offers them. Gives up quietly after a minute. */
    private void autoStep() {
        long now = System.currentTimeMillis();
        int n = store.count();
        if (n != lastCount) { lastCount = n; lastChange = now; }
        if (n > 0 && now - lastChange >= SETTLE_MS) {
            autoFired = true;
            hint.setVisibility(View.GONE);
            showStreams(true);
        } else if (now - autoStart > AUTO_WINDOW_MS) {
            autoFired = true;
            hint.setText("No video found yet. Start playing it, then tap ⬇.");
        }
    }

    // ------------------------------------------------------------------ what the page loads

    /** A request the page made (network level): is it a stream? */
    private void seen(String url, Map<String, String> headers) {
        String type = null;
        if (HLS.matcher(url).find()) type = "hls";
        else if (DASH.matcher(url).find()) type = "dash";
        else if (FILE.matcher(url).find() && !SEGMENT.matcher(url).find()) type = "file";
        if (type != null) store.add(type, url, "net", headers == null ? null : headers.get("Referer"), 0);
    }

    /** What the page's own scripts report (page text, fetch/XHR replies, MediaSource). */
    private final class Bridge {
        @JavascriptInterface public void report(String json) {
            try {
                JSONObject o = new JSONObject(json);
                String kind = o.optString("kind"), url = o.optString("url"), via = o.optString("via", "js");
                if (kind.equals("mse")) { store.sawMse(); return; }
                if (kind.equals("bin") || kind.equals("fail")) { store.note("[" + kind + "] " + o.optString("info") + " " + url); return; }
                if (kind.equals("hls") || kind.equals("dash") || kind.equals("file")) {
                    store.add(kind, url, via, null, o.optLong("size", 0));
                    String body = o.optString("body", "");
                    if (!body.isEmpty() && (body.trim().startsWith("#EXTM3U") || body.contains("<MPD"))) Bodies.put(url, body);
                }
            } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ choosing and starting a download

    private String pageTitle() {
        String t = web.getTitle();
        if (t == null || t.trim().isEmpty() || t.startsWith("http")) t = Http.host(String.valueOf(web.getUrl()));
        return t;
    }

    private void showStreams() { showStreams(false); }

    private void showStreams(boolean autoPick) {
        final List<Stream> raw = store.sorted();
        if (raw.isEmpty()) { if (!autoPick) showStreamList(raw); return; }
        Toast.makeText(this, "Checking streams…", Toast.LENGTH_SHORT).show();
        final java.util.Map<Stream, Job.Request> reqs = new java.util.HashMap<>();
        for (Stream s : raw) reqs.put(s, request(s));
        new Thread(() -> {
            List<Stream> list = Pipeline.dropChildren(raw, reqs); // one entry per video, not one per quality file
            runOnUiThread(() -> {
                if (autoPick && list.size() == 1) resolve(list.get(0)); // exactly one: take it, go to the quality choice
                else if (!autoPick || !list.isEmpty()) showStreamList(list);
            });
        }).start();
    }

    private void showStreamList(List<Stream> list) {
        AlertDialog.Builder d = new AlertDialog.Builder(this).setNeutralButton("Copy details", (x, i) -> copyDetails());
        if (list.isEmpty()) {
            d.setTitle("No video found yet")
             .setMessage("Start playing the video, wait a few seconds, then tap again."
                     + (store.mse() ? "\n\nThis page plays video from memory (a blob stream) and no download link has been seen so far." : ""))
             .setPositiveButton("OK", null).show();
            return;
        }
        CharSequence[] items = new CharSequence[list.size()];
        for (int i = 0; i < items.length; i++) items[i] = list.get(i).label();
        d.setTitle("Streams found (" + list.size() + ")").setItems(items, (x, i) -> resolve(list.get(i)))
         .setNegativeButton("Close", null).show();
    }

    private void copyDetails() {
        ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                .setPrimaryClip(ClipData.newPlainText("details", store.report(String.valueOf(web.getUrl()))));
        Toast.makeText(this, "Copied. Paste it in the chat", Toast.LENGTH_SHORT).show();
    }

    private Job.Request request(Stream s) {
        Job.Request r = new Job.Request();
        r.type = s.type;
        r.url = s.url;
        r.pageUrl = String.valueOf(web.getUrl());
        r.referer = s.referer;
        r.ua = web.getSettings().getUserAgentString();
        return r;
    }

    private void resolve(Stream s) {
        Toast.makeText(this, "Reading the stream…", Toast.LENGTH_SHORT).show();
        final Job.Request req = request(s);
        new Thread(() -> {
            try {
                List<Pipeline.Option> opts = Pipeline.options(req, new Http.Cancel());
                runOnUiThread(() -> choose(req, opts));
            } catch (Exception e) {
                runOnUiThread(() -> new AlertDialog.Builder(this).setTitle("Can't use this stream")
                        .setMessage(String.valueOf(e.getMessage()))
                        .setNeutralButton("Copy details", (x, i) -> copyDetails()).setPositiveButton("OK", null).show());
            }
        }).start();
    }

    private void choose(Job.Request req, List<Pipeline.Option> opts) {
        if (opts.size() == 1) { start(req, opts.get(0)); return; }
        CharSequence[] items = new CharSequence[opts.size()];
        for (int i = 0; i < items.length; i++) items[i] = opts.get(i).label;
        new AlertDialog.Builder(this).setTitle("Download").setItems(items, (x, i) -> start(req, opts.get(i)))
                .setNegativeButton("Cancel", null).show();
    }

    /** Asks what to call the file (suggesting the page title and the quality), then starts the download. */
    private void start(Job.Request req, Pipeline.Option o) {
        req.quality = o.quality;
        req.audioOnly = o.audioOnly;
        final String title = pageTitle();
        final String suggestion = Util.sanitize(title) + (o.audioOnly ? " (audio)" : o.quality > 0 ? " (" + o.quality + "p)" : "");

        final EditText name = new EditText(this);
        name.setText(suggestion);
        name.setSingleLine(true);
        name.setSelectAllOnFocus(true);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Save as")
                .setMessage(o.audioOnly ? "Saved as audio (.m4a) in Downloads/YT-Downloader" : "The extension is added for you. Saved in Downloads/YT-Downloader")
                .setView(box)
                .setPositiveButton("Download", (x, i) -> {
                    String chosen = name.getText().toString().trim();
                    Job job = new Job(chosen.isEmpty() ? title : chosen, req);
                    job.name = chosen.isEmpty() ? null : chosen;
                    DownloadService.start(getApplicationContext(), job);
                    Toast.makeText(this, "Downloading… (see the Downloads list)", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Cancel", null)
                .create();
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
    }

    @Override public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        store.clear();
        if (web != null) { web.stopLoading(); web.destroy(); }
        super.onDestroy();
    }
}

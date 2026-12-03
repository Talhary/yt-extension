package com.ytdl.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Paste a link, tap Open: the app opens it, finds the video and downloads it. */
public class MainActivity extends Activity {
    private EditText input;
    private ListView list;
    private TextView blockStatus;
    private TextView empty;
    private List<Job> jobs = Job.snapshot();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return jobs.size(); }
        @Override public Object getItem(int i) { return jobs.get(jobs.size() - 1 - i); } // newest first
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View v, ViewGroup parent) { return row((Job) getItem(i)); }
    };
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Http.cookies = url -> CookieManager.getInstance().getCookie(url);
        BlockEngine.init(getApplicationContext()); // loads the ad-blocking rules and checks for newer ones

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F0F10"));
        root.setPadding(dp(20), dp(36), dp(20), dp(12));

        TextView title = text("Video Downloader", 26, "#FFFFFF");
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);
        TextView sub = text("Paste a video link. The app opens it and finds the video for you.", 14, "#9A9AA0");
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        input = new EditText(this);
        input.setHint("https://…");
        input.setHintTextColor(Color.parseColor("#6A6A70"));
        input.setTextColor(Color.WHITE);
        input.setTextSize(15);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_GO);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(round("#1E1E21", 12));
        input.setOnEditorActionListener((v, a, e) -> { open(); return true; });
        root.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, dp(6));
        TextView paste = button("Paste", false);
        paste.setOnClickListener(v -> paste());
        TextView open = button("Open", true);
        open.setOnClickListener(v -> open());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.rightMargin = dp(8);
        row.addView(paste, lp);
        row.addView(open, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(row);

        // ad blocker: on/off, status, tap the text to check for new rules now
        LinearLayout ab = new LinearLayout(this);
        ab.setOrientation(LinearLayout.HORIZONTAL);
        ab.setGravity(Gravity.CENTER_VERTICAL);
        ab.setPadding(dp(14), dp(10), dp(10), dp(10));
        ab.setBackground(round("#17171A", 12));
        LinearLayout abText = new LinearLayout(this);
        abText.setOrientation(LinearLayout.VERTICAL);
        abText.addView(text("Ad blocker", 15, "#FFFFFF"));
        blockStatus = text("", 12, "#9A9AA0");
        abText.addView(blockStatus);
        abText.setOnClickListener(v -> { BlockEngine.updateAsync(getApplicationContext()); Toast.makeText(this, "Checking for new rules…", Toast.LENGTH_SHORT).show(); });
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(BlockEngine.enabled());
        sw.setOnCheckedChangeListener((b2, on) -> BlockEngine.setEnabled(getApplicationContext(), on));
        ab.addView(abText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ab.addView(sw);
        root.addView(ab);

        TextView head = text("Downloads", 13, "#9A9AA0");
        head.setPadding(0, dp(18), 0, dp(6));
        root.addView(head);

        list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> jobClicked((Job) adapter.getItem(i)));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        empty = text("Nothing downloaded yet", 14, "#6A6A70");
        empty.setGravity(Gravity.CENTER);
        root.addView(empty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (b == null) handleIntent(getIntent()); // not when the screen is only being recreated (rotation)
        tick();
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); handleIntent(i); }

    static final String ACTION_OPEN = "com.ytdl.mobile.action.OPEN";

    /**
     * A link handed over by another app: shared text, a tapped web link ("Open with"), selected text, an
     * ytdl:// link, or an explicit com.ytdl.mobile.action.OPEN intent (data = the link, or extra "url" / EXTRA_TEXT).
     */
    private void handleIntent(Intent i) {
        if (i == null || i.getAction() == null) return;
        String act = i.getAction(), link = null;
        if (Intent.ACTION_SEND.equals(act)) {
            link = Links.fromText(i.getStringExtra(Intent.EXTRA_TEXT));
        } else if (Intent.ACTION_VIEW.equals(act)) {
            link = Links.fromData(i.getDataString());
        } else if (Intent.ACTION_PROCESS_TEXT.equals(act)) {
            CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            link = Links.fromText(t == null ? null : t.toString());
        } else if (ACTION_OPEN.equals(act)) {
            link = Links.fromData(i.getDataString());
            if (link == null) link = Links.fromText(i.getStringExtra(Intent.EXTRA_TEXT));
            if (link == null) link = Links.fromText(i.getStringExtra("url"));
        } else {
            return; // MAIN (launcher) and anything else
        }
        setIntent(new Intent()); // handled: don't open it again when the screen is recreated
        if (link == null) { Toast.makeText(this, "No web link found", Toast.LENGTH_SHORT).show(); return; }
        input.setText(link);
        go(link, true); // from another app: find the video and offer it without any more taps
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && input.getText().length() == 0) {
            String c = clip();
            if (c != null && URL.matcher(c).find()) { input.setText(c.trim()); input.setSelection(input.getText().length()); }
        }
    }

    private String clip() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData d = cm.getPrimaryClip();
        if (d == null || d.getItemCount() == 0 || d.getItemAt(0).getText() == null) return null;
        return d.getItemAt(0).getText().toString();
    }

    private void paste() {
        String c = clip();
        if (c == null) { Toast.makeText(this, "The clipboard is empty", Toast.LENGTH_SHORT).show(); return; }
        input.setText(c.trim());
        input.setSelection(input.getText().length());
    }

    private void open() {
        String raw = input.getText().toString().trim();
        if (raw.isEmpty()) { Toast.makeText(this, "Paste a link first", Toast.LENGTH_SHORT).show(); return; }
        Matcher m = URL.matcher(raw);
        String url;
        if (m.find()) url = m.group();
        else if (raw.contains(".") && !raw.contains(" ")) url = "https://" + raw;
        else url = "https://www.google.com/search?q=" + android.net.Uri.encode(raw);
        go(url, false);
    }

    private void go(String url, boolean auto) {
        startActivity(new Intent(this, BrowserActivity.class).putExtra("url", url).putExtra("auto", auto));
    }

    // ------------------------------------------------------------------ downloads list

    private void tick() {
        jobs = Job.snapshot();
        adapter.notifyDataSetChanged();
        blockStatus.setText(BlockEngine.statusText(getApplicationContext()) + (BlockEngine.enabled() ? " · tap to update" : ""));
        empty.setVisibility(jobs.isEmpty() ? View.VISIBLE : View.GONE);
        list.setVisibility(jobs.isEmpty() ? View.GONE : View.VISIBLE);
        ui.postDelayed(this::tick, 700);
    }

    private View row(Job j) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(dp(14), dp(12), dp(14), dp(12));
        r.setBackground(round("#17171A", 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        r.setLayoutParams(new android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView t = text(j.fileName.isEmpty() ? j.title : j.fileName, 15, "#FFFFFF");
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.addView(t);
        String status;
        switch (j.state) {
            case "queued": status = "Waiting…"; break;
            case "downloading": status = Math.round(j.progress * 100) + "%"; break;
            case "saving": status = "Saving…"; break;
            case "done": status = "Done · tap to open" + (j.error.isEmpty() ? "" : "\n" + j.error); break;
            case "cancelled": status = "Cancelled"; break;
            default: status = "Failed: " + j.error;
        }
        TextView s = text(status, 12, j.state.equals("error") ? "#FF7A7A" : "#9A9AA0");
        s.setPadding(0, dp(3), 0, 0);
        r.addView(s);
        if (j.active()) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(100);
            pb.setProgress((int) Math.round(j.progress * 100));
            pb.setPadding(0, dp(6), 0, 0);
            r.addView(pb);
        }
        FrameHolder h = new FrameHolder(this);
        h.addView(r, lp);
        return h;
    }

    /** Wrapper so the row's bottom margin works inside a ListView. */
    private static final class FrameHolder extends LinearLayout {
        FrameHolder(Context c) { super(c); setOrientation(VERTICAL); }
    }

    private void jobClicked(Job j) {
        if (j.active()) {
            new AlertDialog.Builder(this).setTitle("Cancel this download?")
                    .setPositiveButton("Cancel download", (d, w) -> j.cancel.on = true).setNegativeButton("Keep", null).show();
        } else if (j.state.equals("done") && j.result != null) {
            try {
                String name = j.fileName.toLowerCase();
                String mime = name.endsWith(".m4a") || name.endsWith(".mp3") ? "audio/*" : "video/*";
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(j.result, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (Exception e) { Toast.makeText(this, "No app to open it. It is in Downloads/YT-Downloader", Toast.LENGTH_LONG).show(); }
        } else if (j.state.equals("error")) {
            new AlertDialog.Builder(this).setTitle("Download failed").setMessage(j.error).setPositiveButton("OK", null).show();
        }
    }

    // ------------------------------------------------------------------ small ui helpers

    private TextView text(String s, int sp, String color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.parseColor(color));
        return t;
    }

    private TextView button(String s, boolean primary) {
        TextView t = text(s, 16, "#FFFFFF");
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(13), dp(12), dp(13));
        t.setBackground(round(primary ? "#2F7BFF" : "#26262A", 12));
        return t;
    }

    private GradientDrawable round(String color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(radiusDp));
        g.setColor(Color.parseColor(color));
        return g;
    }

    @Override protected void onDestroy() { ui.removeCallbacksAndMessages(null); super.onDestroy(); }
}

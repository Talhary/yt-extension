package com.ytdl.mobile;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * The ad blocker as the app uses it: loads the downloaded filter lists, checks for new ones on every launch
 * (a cheap conditional request) and again every 24 hours in the background.
 */
final class BlockEngine {
    private BlockEngine() {}

    private static volatile Adblock ad;
    private static volatile boolean enabled = true;
    private static volatile String status = "Starting…";
    private static boolean started;
    private static final long DAY = 24L * 60 * 60 * 1000;

    private static File dir(Context c) { return new File(c.getFilesDir(), "filters"); }
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("blocker", Context.MODE_PRIVATE); }

    /** Call at app launch. */
    static synchronized void init(Context app) {
        enabled = prefs(app).getBoolean("enabled", true);
        scheduleDaily(app);
        if (started) return;
        started = true;
        new Thread(() -> {
            if (FilterLists.file(dir(app), FilterLists.LISTS[0][0]).exists()) load(app); // use what we have right away
            update(app);                                                                   // then check for newer lists
        }, "blocker-init").start();
    }

    /** Checks for newer lists now (launch / daily job / "Update now"); reloads the rules if anything changed. */
    static void update(Context app) {
        status = "Updating rules…";
        int changed = FilterLists.update(dir(app), FilterLists.LISTS);
        if (changed > 0 || ad == null) load(app); else status = describe(app);
    }

    private static void load(Context app) {
        status = "Loading rules…";
        Adblock a = FilterLists.build(dir(app), FilterLists.LISTS);
        ad = a.ruleCount() > 0 ? a : null;
        status = describe(app);
    }

    private static String describe(Context app) {
        Adblock a = ad;
        if (a == null) return "No rules yet (needs a connection)";
        long t = FilterLists.lastChecked(dir(app));
        long mins = t == 0 ? -1 : (System.currentTimeMillis() - t) / 60000;
        String when = mins < 0 ? "" : mins < 2 ? " · checked just now" : mins < 120 ? " · checked " + mins + " min ago"
                : mins < 2880 ? " · checked " + (mins / 60) + " h ago" : " · checked " + (mins / 1440) + " days ago";
        return String.format(java.util.Locale.US, "%,d rules%s", a.ruleCount(), when);
    }

    static String statusText(Context app) {
        if (!enabled) return "Off";
        String s = status;
        return s.startsWith("Updating") || s.startsWith("Loading") || s.startsWith("Starting") || s.startsWith("No rules") ? s : describe(app);
    }

    static boolean enabled() { return enabled; }

    static void setEnabled(Context app, boolean on) {
        enabled = on;
        prefs(app).edit().putBoolean("enabled", on).apply();
    }

    static void updateAsync(Context app) { new Thread(() -> update(app), "blocker-update").start(); }

    /** Should this subresource request be blocked? */
    static boolean blocks(String url, int type, String pageUrl) {
        Adblock a = ad;
        return enabled && a != null && a.blocks(url, type, pageUrl);
    }

    static String css(String host) {
        Adblock a = ad;
        return enabled && a != null ? a.cosmeticCss(host) : "";
    }

    /** Re-checks the lists once a day even when the app isn't open. */
    private static void scheduleDaily(Context app) {
        try {
            JobScheduler js = app.getSystemService(JobScheduler.class);
            if (js.getPendingJob(1) != null) return;
            js.schedule(new JobInfo.Builder(1, new ComponentName(app, UpdateJob.class))
                    .setPeriodic(DAY)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build());
        } catch (Exception ignored) {}
    }
}

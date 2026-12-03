package com.ytdl.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Runs downloads in the background with a progress notification, so they carry on when the app is closed. */
public class DownloadService extends Service {
    static final String CHANNEL = "downloads";
    private static final int ONGOING = 1;
    private ExecutorService pool;
    private NotificationManager nm;

    /** Queues a job and makes sure the service is running. */
    static void start(Context ctx, Job job) {
        Job.add(job);
        ctx.startForegroundService(new Intent(ctx, DownloadService.class).putExtra("job", job.id));
    }

    @Override public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW));
        pool = Executors.newFixedThreadPool(2);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        showOngoing();
        int id = intent == null ? -1 : intent.getIntExtra("job", -1);
        Job job = null;
        for (Job j : Job.snapshot()) if (j.id == id) job = j;
        if (job == null) { stopIfIdle(); return START_NOT_STICKY; }
        final Job jb = job;
        pool.execute(() -> runJob(jb));
        return START_NOT_STICKY;
    }

    private void runJob(Job job) {
        job.state = "downloading";
        showOngoing();
        Thread ticker = new Thread(() -> {
            try { while (job.active()) { Thread.sleep(1000); showOngoing(); } } catch (InterruptedException ignored) {}
        });
        ticker.start();
        try {
            Pipeline.run(getApplicationContext(), job);
            job.progress = 1;
            job.state = "done";
            notifyDone(job, "Saved: " + job.fileName);
        } catch (Exception e) {
            if (job.cancel.on) {
                job.state = "cancelled";
            } else {
                job.state = "error";
                job.error = String.valueOf(e.getMessage());
                notifyDone(job, "Failed: " + job.error);
            }
        } finally {
            ticker.interrupt();
            showOngoing();
            stopIfIdle();
        }
    }

    private int running() {
        int n = 0;
        for (Job j : Job.snapshot()) if (j.active()) n++;
        return n;
    }

    private void stopIfIdle() {
        if (running() == 0) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
    }

    private void showOngoing() {
        Job first = null;
        int n = 0;
        for (Job j : Job.snapshot()) if (j.active()) { n++; if (first == null) first = j; }
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        if (first == null) {
            b.setContentTitle("Downloads finished");
        } else {
            int pct = (int) Math.round(first.progress * 100);
            b.setContentTitle(n > 1 ? n + " downloads" : first.title)
             .setContentText(first.state.equals("saving") ? "Saving…" : pct + "%")
             .setProgress(100, pct, false);
        }
        Notification nt = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, nt, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(ONGOING, nt);
        } catch (Exception ignored) {}
    }

    private void notifyDone(Job job, String text) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(job.title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(this, job.id, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        nm.notify(100 + job.id, b.build());
    }

    @Override public void onDestroy() { if (pool != null) pool.shutdownNow(); super.onDestroy(); }
    @Override public IBinder onBind(Intent intent) { return null; }
}

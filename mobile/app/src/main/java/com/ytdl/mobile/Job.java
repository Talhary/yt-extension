package com.ytdl.mobile;

import android.net.Uri;

import java.util.ArrayList;
import java.util.List;

/** One download: what to get, how far along it is, and where it ended up. */
final class Job {
    private static int nextId = 1;

    final int id;
    final String title;
    final Request req;
    final Http.Cancel cancel = new Http.Cancel();
    volatile String state = "queued"; // queued, downloading, saving, done, error, cancelled
    volatile double progress;
    volatile String error = "";
    volatile Uri result;
    volatile String fileName = "";
    /** The name the user chose in the "Save as" box (without extension); null = make one from the page title. */
    volatile String name;

    Job(String title, Request req) {
        synchronized (Job.class) { id = nextId++; }
        this.title = title;
        this.req = req;
    }

    boolean active() { return state.equals("queued") || state.equals("downloading") || state.equals("saving"); }

    /** Everything needed to fetch a stream again later (the service runs it in the background). */
    static final class Request {
        String type;        // hls | dash | file
        String url;
        String pageUrl;     // the page it was found on: becomes the Referer
        String referer;     // the Referer the page itself sent for this stream, if known
        String ua;
        int quality;        // short side in px, 0 = best
        boolean audioOnly;
        String audioGroupUrl; // unused for now
    }

    static final List<Job> ALL = new ArrayList<>();

    static Job add(Job j) { synchronized (ALL) { ALL.add(j); } return j; }

    static List<Job> snapshot() { synchronized (ALL) { return new ArrayList<>(ALL); } }
}

// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.FileObserver;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

/** Exchanges user-confirmed captures with the guest's PadCamera application. */
final class TabletCamera {
    static final int REQUEST = 6017;
    private static final Pattern ID = Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private final Activity activity;
    private final File exchange;
    private final SharedPreferences state;
    private FileObserver observer;
    private boolean active;
    private String launched;

    TabletCamera(Activity activity) {
        this.activity = activity;
        exchange = new File(activity.getFilesDir(), "root/private/var/mobile/Media/iDroidCamera");
        state = activity.getSharedPreferences("pad-camera", Context.MODE_PRIVATE);
    }

    void start() {
        if (active && observer != null) return;
        active = true;
        // A full boot can start after the Android activity is already visible.
        if (!exchange.isDirectory() && !exchange.mkdirs()) return;
        observer = new FileObserver(exchange.getPath(), FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override public void onEvent(int event, String path) {
                if (path != null && path.startsWith("take-")) activity.runOnUiThread(() -> consume(path));
            }
        };
        observer.startWatching();
        drain();
    }

    private void drain() {
        if (!active || state.contains("id")) return;
        String[] queued = exchange.list((d,n) -> n.startsWith("take-"));
        if (queued != null) for (String name : queued) {
            consume(name);
            if (state.contains("id")) break;
        }
    }

    void stop() {
        active = false;
        if (observer != null) observer.stopWatching();
        observer = null;
    }

    static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }
    static File cache(Context context, String id) { return new File(context.getCacheDir(), "camera-" + id + ".jpg"); }

    static boolean confirm(Context context, String id) {
        SharedPreferences pending = context.getSharedPreferences("pad-camera", Context.MODE_PRIVATE);
        return id.equals(pending.getString("id", "")) && pending.edit().putBoolean("confirmed", true).commit();
    }

    private void consume(String name) {
        String id = name.substring(5);
        if (!active || !validId(id) || state.contains("id")) return;
        File request = new File(exchange, name);
        if (!request.exists()) return;
        try {
            if (!state.edit().putString("id", id).putBoolean("confirmed", false).commit())
                throw new IllegalStateException("cannot save camera request");
            launched = id;
            activity.startActivityForResult(new Intent(activity, CaptureActivity.class).putExtra("capture", id), REQUEST);
        } catch (RuntimeException error) {
            Log.w("iDroid", "cannot open tablet camera", error);
            request.delete();
            cancel(id);
            discard(id);
        }
    }

    void result(int result) {
        String id = state.getString("id", "");
        if (!validId(id)) return;
        if (!state.getBoolean("confirmed", false)) {
            if (result != Activity.RESULT_OK) {
                cancel(id);
                discard(id);
                return;
            }
            if (!confirm(activity, id)) return;
        }
        transfer(id);
    }

    void recover() {
        String id = state.getString("id", "");
        if (!validId(id)) return;
        if (state.getBoolean("confirmed", false)) {
            transfer(id);
        } else if (!id.equals(launched)) {
            // The panel has resumed without a camera result. This request belonged to an
            // older panel instance, for example before an APK update closed its task.
            cancel(id);
            discard(id);
        }
    }

    private boolean copying;
    private void transfer(String id) {
        if (copying || !validId(id)) return;
        copying = true;
        new Thread(() -> {
            File destination = new File(exchange, "photo-" + id + ".jpg");
            try {
                File source = cache(activity, id);
                if (!destination.exists()) {
                    if (source.length() == 0) throw new IOException("missing photograph");
                    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
                }
                activity.runOnUiThread(() -> { copying = false; discard(id); });
            } catch (IOException error) {
                Log.w("iDroid", "tablet camera transfer incomplete", error);
                activity.runOnUiThread(() -> copying = false);
            }
        }, "tablet-camera-save").start();
    }

    private void cancel(String id) {
        try { new File(exchange, "cancel-" + id).createNewFile(); }
        catch (IOException e) { Log.w("iDroid", "cannot report camera cancellation", e); }
    }

    private void discard(String id) {
        new File(exchange, "take-" + id).delete();
        cache(activity, id).delete();
        // Completion can arrive from an Activity that was replaced while copying.
        // It owns only this request, never a newer Activity's pending capture.
        if (id.equals(state.getString("id", ""))) state.edit().clear().commit();
        if (id.equals(launched)) launched = null;
        // Requests observed while busy remain on disk; resume them after completion.
        if (active && !new File(exchange, "take-" + id).exists())
            new android.os.Handler(activity.getMainLooper()).post(this::drain);
    }
}

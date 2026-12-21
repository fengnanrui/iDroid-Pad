// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/** Replay rendering and input against the real Android view and panel packet writer. */
public final class PanelChecks extends Instrumentation {
    private int checks;
    private static Object get(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(o);
    }
    private static void set(Object o, String name, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(name); f.setAccessible(true); f.set(o, value);
    }
    private void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
    private void event(PanelView panel, long time, int action, float x, float y) {
        MotionEvent e = MotionEvent.obtain(time, time, action, x, y, 0);
        try { panel.onTouchEvent(e); } finally { e.recycle(); }
    }
    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        PanelCheckActivity activity = null;
        try {
            Intent intent = new Intent(getTargetContext(), PanelCheckActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity = (PanelCheckActivity) startActivitySync(intent);
            waitForIdleSync();
            final PanelCheckActivity target = activity;
            final Throwable[] error = {null};
            runOnMainSync(() -> { try { replay(target); } catch (Throwable t) { error[0] = t; } });
            if (error[0] != null) throw new AssertionError("panel replay", error[0]);
            result.putString("stream", "PASS " + checks + " production panel checks\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable e) {
            result.putString("stream", android.util.Log.getStackTraceString(e));
            finish(Activity.RESULT_CANCELED, result);
        } finally {
            if (activity != null) { final Activity a = activity; runOnMainSync(a::finish); }
        }
    }
    @SuppressWarnings("unchecked")
    private void replay(PanelCheckActivity activity) throws Exception {
        PanelView view = activity.panel;
        PanelLink link = new PanelLink(view, activity);
        view.setLink(link);
        // No transport thread or guest: capture exactly the packets a guest would receive.
        Socket socket = new Socket();
        set(link, "socket", socket);
        ArrayDeque<byte[]> queue = (ArrayDeque<byte[]>) get(link, "outgoing");
        set(view, "connected", true);
        set(view, "ready", true);
        set(view, "connectedAt", SystemClock.uptimeMillis() - 200000L);
        set(view, "splashStart", 0L);
        ByteBuffer rgba = ByteBuffer.allocate(1512 * 2316 * 4);
        check(view.onFrame(1512, 2316, rgba), "software frame accepted");
        for (int[] size : new int[][] {{1001,701}, {701,1001}, {1600,2560}, {2560,1600}}) {
            view.layout(0, 0, size[0], size[1]);
            RectF screen = new RectF((RectF) get(view, "screen"));
            check(screen.width() > 0 && screen.height() > 0, "nonempty panel");
            check(screen.left >= 0 && screen.top >= 0 && screen.right <= size[0] && screen.bottom <= size[1], "panel fits resized view");
            check(screen.left == Math.round(screen.left) && screen.top == Math.round(screen.top)
                    && screen.right == Math.round(screen.right) && screen.bottom == Math.round(screen.bottom), "integer GPU/touch edges");
            check(Math.abs(screen.centerX() - size[0]/2f) <= .5f && Math.abs(screen.centerY() - size[1]/2f) <= .5f, "centered panel");
        }
        RectF r = (RectF) get(view, "screen");
        float[][] expected = {{.25f,.75f}, {.25f,.25f}, {.75f,.25f}, {.75f,.75f}};
        for (int rotation = 0; rotation < 4; rotation++) {
            set(view, "panelRotation", rotation);
            set(view, "splashStart", 0L);
            queue.clear();
            long time = SystemClock.uptimeMillis();
            event(view,time,MotionEvent.ACTION_DOWN,r.left+r.width()*.25f,r.top+r.height()*.75f);
            check(queue.size() == 1, "one immediate touch packet");
            ByteBuffer packet = ByteBuffer.wrap(queue.removeFirst()).order(ByteOrder.LITTLE_ENDIAN);
            int first = packet.getInt();
            if (first == 0x4d544449) {
                check(packet.getLong() == time*1000000L, "original sample timestamp");
                packet.position(20);
            } else {
                // Consecutive samples at the same timestamp legitimately reuse IDTM.
                check(first == 0x43544449 && ((Long) get(link,"touchTime")) == time*1000000L,
                        "unchanged sample timestamp retained");
                packet.position(0);
            }
            check(packet.getInt() == 0x43544449, "touch wire type");
            packet.getInt();
            check(packet.getInt() == PanelLink.DOWN, "touch begins");
            check(Math.abs(packet.getFloat()-expected[rotation][0]) < .0001f
                    && Math.abs(packet.getFloat()-expected[rotation][1]) < .0001f, "rotation maps to guest coordinates");
            event(view,time+1,MotionEvent.ACTION_CANCEL,r.centerX(),r.centerY());
        }
        view.onConnection(link,true);
        Runnable old = (Runnable) get(view,"readyRedraw");
        view.onConnection(link,true);
        Object current = get(view,"readyRedraw");
        old.run();
        check(get(view,"readyRedraw") == current, "old connection cannot consume current redraw");
        view.onConnection(link,false);
        check(get(view,"readyRedraw") == null, "disconnect cancels redraw");
        ((Runnable) current).run();
        check(get(view,"readyRedraw") == null, "late redraw stays cancelled");
        Method read = PanelLink.class.getDeclaredMethod("readFrame",DataInputStream.class,int.class,int.class);
        read.setAccessible(true);
        read.invoke(link,new DataInputStream(new ByteArrayInputStream(new byte[16])),2,2);
        check(get(link,"frameBuffer") != null, "software staging retained");
        link.releaseFrameBuffer();
        check(get(link,"frameBuffer") == null, "GPU handoff drops staging");
        read.invoke(link,new DataInputStream(new ByteArrayInputStream(new byte[16])),2,2);
        check(get(link,"frameBuffer") != null, "software fallback can resume");
        view.setLink(null);
        socket.close();
        check("iPad19,1".equals(Device.TABLET.model), "Mini firmware profile preserved");
    }
}

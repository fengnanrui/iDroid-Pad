// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.graphics.ImageFormat;
import android.media.ImageReader;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.SystemClock;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercise the real socket replacement path without permission to open a physical camera. */
final class CameraReconnectChecks {
    private static Object get(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
    private static void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }
    private interface Work { void run() throws Exception; }
    private static void onCameraThread(CameraLink link, Work work) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Throwable[] error = {null};
        if (!((Handler) get(link, "handler")).post(() -> {
            try { work.run(); } catch (Throwable t) { error[0] = t; }
            finally { done.countDown(); }
        })) throw new AssertionError("camera handler stopped");
        if (!done.await(5, TimeUnit.SECONDS)) throw new AssertionError("camera handler stalled");
        if (error[0] != null) throw new AssertionError("camera handler", error[0]);
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static int run(Activity activity) throws Exception {
        Class<?> clientClass = Class.forName("dev.idroid.panel.CameraLink$Client");
        Constructor<?> constructor = clientClass.getDeclaredConstructor(LocalSocket.class, boolean.class);
        constructor.setAccessible(true);
        try (CameraLink link = new CameraLink(activity);
             LocalSocket previousSocket = new LocalSocket();
             LocalSocket nextSocket = new LocalSocket()) {
            Object previous = constructor.newInstance(previousSocket, false);
            onCameraThread(link, () -> {
                set(link, "current", previous);
                set(link, "activeClient", previous);
                set(link, "reader", ImageReader.newInstance(2, 2, ImageFormat.YUV_420_888, 2));
            });
            // Replacement disappears before open(): its cleanup must also retire the previous
            // owner's resources. The test manifest has no CAMERA permission.
            try (LocalSocket replacement = new LocalSocket()) {
                replacement.connect(new LocalSocketAddress(new File(activity.getFilesDir(), "camera.sock").toString(),
                        LocalSocketAddress.Namespace.FILESYSTEM));
                replacement.getOutputStream().write(5);
                replacement.getOutputStream().flush();
            }
            for (int i = 0; i < 100 && get(link, "current") == previous; i++) SystemClock.sleep(10);
            check(get(link, "current") != previous, "replacement reached camera endpoint");
            final boolean[] released = {false};
            for (int i = 0; i < 100 && !released[0]; i++) {
                onCameraThread(link, () -> released[0] = get(link, "activeClient") == null && get(link, "reader") == null);
                if (!released[0]) SystemClock.sleep(10);
            }
            check(released[0], "replacement disconnect must release previous camera resources");

            // A delayed cleanup for that previous owner must not close a newer owner's reader.
            Object next = constructor.newInstance(nextSocket, false);
            onCameraThread(link, () -> {
                set(link, "activeClient", next);
                ImageReader reader = ImageReader.newInstance(2, 2, ImageFormat.YUV_420_888, 2);
                set(link, "reader", reader);
                Method release = CameraLink.class.getDeclaredMethod("releaseCameraIf", clientClass);
                release.setAccessible(true);
                release.invoke(link, previous);
                check(get(link, "activeClient") == next, "old cleanup keeps new owner");
                check(get(link, "reader") == reader, "old cleanup keeps new reader");
            });
        }
        return 4;
    }
}

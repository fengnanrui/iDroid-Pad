// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * This project's own files for iOS's side that the package carries as assets and puts into
 * the root at every boot, so that they are always of the package's build: the speaker's
 * driver (guest/audio, scripts/build-audio.sh), which scripts/install-audio.sh puts there
 * from a computer, and the app installer's daemon (guest/installer, scripts/build-installer.sh;
 * scripts/install-installer.sh), with its launchd job; and the managed preference for an
 * 8-bit framebuffer, in a Data volume made without it.
 */
final class GuestFiles {
    private static final String TAG = "iDroid";

    private GuestFiles() { }

    static boolean upgradeV02(Context c, File root) {
        File marker = new File(root, ".pad-prepared-v02");
        if (marker.isFile()) return true;
        try {
            Process p = new ProcessBuilder(c.getApplicationInfo().nativeLibraryDir + "/libfwprep.so",
                    "upgrade-v02", root.getPath()).redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "upgrade-v02.log")).start();
            if (!p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            if (p.exitValue() != 0) {
                Log.e(TAG, "Firmware update failed. See files/upgrade-v02.log");
                return false;
            }
            return marker.createNewFile() || marker.isFile();
        } catch (IOException e) {
            Log.e(TAG, "Cannot upgrade the prepared firmware", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    static void install(Context c, File root) {
        copy(c, "assets/audio/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
        copy(c, "assets/daemons/", new File(root, "usr/libexec"));
        daemonJobs(c, root);
        stageCamera(c, root);
        registry(c, root);
    }

    /**
     * The IOKit registry of this build's fwprep: `fwprep registry -root` makes it again when an
     * older one made it, from the device tree the root keeps, or, in a root installed before
     * it kept one, from the download's or by updating the existing registry in place.
     */
    private static void registry(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File tree = new File(FirmwareDownload.dir(c), "DeviceTree.d27ap.im4p");
        java.util.List<String> cmd = new java.util.ArrayList<>(
                Arrays.asList(fwprep.getPath(), "registry", "-root", root.getPath()));
        if (tree.exists()) cmd.add(tree.getPath());
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-registry.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot make the registry again", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void stageCamera(Context c, File root) {
        File inbox = new File(root, "private/var/mobile/Media/iDroidInbox");
        String version;
        try (InputStream in = c.getAssets().open("pad-camera.sha256")) {
            version = new String(readAll(in), java.nio.charset.StandardCharsets.US_ASCII).trim();
        } catch (IOException error) {
            Log.w(TAG, "camera version unavailable", error);
            return;
        }
        if (!version.matches("[0-9a-f]{64}")) return;
        File marker = new File(root, "private/var/mobile/Media/.idroid-pad-camera-" + version);
        if (marker.exists()) return;
        File part = new File(inbox, "pad-camera.part"), ready = new File(inbox, "pad-camera");
        if (!ready.exists() && copy(c, "assets/camera/", part) == 0) return;
        if (ready.exists() || part.renameTo(ready)) {
            try { marker.createNewFile(); }
            catch (IOException e) { Log.w(TAG, "cannot mark camera staging", e); }
        }
    }

    /**
     * fwprep owns the job cache, which a firmware install replaces: `fwprep job` decides what
     * a root needs (an older prune version, a missing stamp, iDroid's jobs, the guest daemons
     * present) and changes nothing where it is current, so it runs before every boot.
     */
    private static void daemonJobs(Context c, File root) {
        if (!new File(root, "System/Library/xpc/launchd.plist").exists()) return;
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: no app installer");
                return;
            }
            Process p = new ProcessBuilder(fwprep.getPath(), "job", "-root", root.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot add the installer's job", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The package's files under `prefix` into `to`, where they differ; none: nothing.
     * Returns how many files the package has there (0 also when it cannot be read).
     */
    private static int copy(Context c, String prefix, File to) {
        int files = 0;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                files++;
                File f = new File(to, e.getName().substring(prefix.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in);
                }
                if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) continue;
                // A new file, not the old one written over: a process that has it mapped keeps its own.
                File fresh = new File(f.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                }
                if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                f.setExecutable(true, false);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
        return files;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}

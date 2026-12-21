// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Real temporary files and worker threads; no Android device or firmware. */
public final class CapturePhotoTest {
    static final byte[] JPEG = {(byte)0xff, (byte)0xd8, 1, 2, 3, (byte)0xff, (byte)0xd9};
    static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    static void await(CountDownLatch latch) {
        try { check(latch.await(3, TimeUnit.SECONDS), "latch deadline"); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }
    static void until(BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean()) {
            check(System.nanoTime() < deadline, "state deadline");
            Thread.sleep(2);
        }
    }
    static final class Fixture implements AutoCloseable {
        final Thread main = Thread.currentThread();
        final Path dir = Files.createTempDirectory("pad-capture-");
        final File output = dir.resolve("camera-request.jpg").toFile();
        final ConcurrentLinkedQueue<Runnable> ui = new ConcurrentLinkedQueue<>();
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicInteger decoded = new AtomicInteger(), discarded = new AtomicInteger(), released = new AtomicInteger();
        final AtomicBoolean confirmed = new AtomicBoolean();
        volatile CountDownLatch decodeEntered, decodeResume, confirmEntered, confirmResume;
        volatile boolean invalid, refuseConfirm;
        final CapturePhoto<String> photo;

        Fixture() throws IOException {
            photo = new CapturePhoto<>(output, new CapturePhoto.Codec<String>() {
                public String decode(File file) throws IOException {
                    check(Thread.currentThread() != main, "decode ran on UI");
                    int count = decoded.incrementAndGet();
                    if (count == 1 && decodeEntered != null) { decodeEntered.countDown(); await(decodeResume); }
                    if (invalid) throw new IOException("invalid image fixture");
                    return Arrays.toString(Files.readAllBytes(file.toPath()));
                }
                public void discard(String unused) { discarded.incrementAndGet(); }
            }, new CapturePhoto.Owner() {
                public boolean confirmed() { check(Thread.currentThread() != main, "prefs read on UI"); return confirmed.get(); }
                public boolean confirm() {
                    check(Thread.currentThread() != main, "confirmation ran on UI");
                    if (confirmEntered != null) { confirmEntered.countDown(); await(confirmResume); }
                    if (refuseConfirm) return false;
                    confirmed.set(true); return true;
                }
            }, ui::add, worker);
        }
        void fresh() throws Exception { photo.restore(null); until(() -> photo.snapshot().state == CapturePhoto.State.EMPTY); flushUi(); }
        void flushUi() { for (Runnable r; (r = ui.poll()) != null;) r.run(); }
        void save(byte[] bytes) {
            check(photo.save(ByteBuffer.wrap(bytes), () -> {
                check(Thread.currentThread() != main, "image release ran on UI"); released.incrementAndGet();
            }), "save rejected");
        }
        void ready() throws Exception { until(() -> photo.snapshot().state == CapturePhoto.State.READY); }
        public void close() throws IOException {
            if (decodeResume != null) decodeResume.countDown();
            if (confirmResume != null) confirmResume.countDown();
            photo.close();
            try { check(worker.awaitTermination(3, TimeUnit.SECONDS), "worker leak"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        // A blocked decoder cannot block the caller or expose partial files. Rotation
        // replaces only the observer; the same save and immutable result continue.
        try (Fixture f = new Fixture()) {
            f.fresh(); f.decodeEntered = new CountDownLatch(1); f.decodeResume = new CountDownLatch(1);
            AtomicInteger oldUi = new AtomicInteger(), newUi = new AtomicInteger();
            f.photo.attach(s -> oldUi.incrementAndGet()); f.flushUi();
            f.save(JPEG); await(f.decodeEntered);
            check(f.released.get() == 1, "Image held during decoding");
            check(f.photo.snapshot().state == CapturePhoto.State.SAVING, "partial result exposed");
            check(!f.output.exists(), "unconfirmed JPEG published");
            int old = oldUi.get(); f.photo.attach(null); f.photo.attach(s -> newUi.incrementAndGet());
            f.decodeResume.countDown(); f.ready(); f.flushUi();
            check(oldUi.get() == old && newUi.get() > 0, "old activity callback");
            check(Arrays.equals(JPEG, Files.readAllBytes(f.photo.snapshot().file.toPath())), "JPEG changed");
            f.photo.confirm(); until(() -> f.photo.snapshot().state == CapturePhoto.State.CONFIRMED);
            check(Arrays.equals(JPEG, Files.readAllBytes(f.output.toPath())), "confirmed bytes changed");
        }
        // Retaking while old decode completes must not overwrite the next photograph.
        try (Fixture f = new Fixture()) {
            f.fresh(); f.decodeEntered = new CountDownLatch(1); f.decodeResume = new CountDownLatch(1);
            f.save(JPEG); await(f.decodeEntered); f.photo.retake();
            byte[] next = {9, 8, 7}; f.save(next); f.decodeResume.countDown(); f.ready();
            check(f.discarded.get() == 1, "stale preview not released");
            check(Arrays.equals(next, Files.readAllBytes(f.photo.snapshot().file.toPath())), "old capture won");
            check(f.dir.toFile().list().length == 1, "stale candidate leaked");
        }
        // Cancel before queued I/O starts still releases the accepted Image exactly once.
        try (Fixture f = new Fixture()) {
            f.fresh(); CountDownLatch blocked = new CountDownLatch(1), resume = new CountDownLatch(1);
            f.photo.releaseAfterWork(() -> { blocked.countDown(); await(resume); }); await(blocked);
            f.save(JPEG); f.photo.close(); resume.countDown();
            check(f.worker.awaitTermination(3, TimeUnit.SECONDS), "cancel worker leak");
            check(f.released.get() == 1 && f.dir.toFile().list().length == 0, "canceled write leaked");
        }
        // Disk write/decoder errors remain retryable and never mark the request confirmed.
        try (Fixture f = new Fixture()) {
            f.fresh(); f.save(new byte[0]); until(() -> f.photo.snapshot().state == CapturePhoto.State.ERROR);
            check(!f.confirmed.get() && !f.output.exists(), "empty capture confirmed");
            f.photo.retake(); f.invalid = true; f.save(JPEG);
            until(() -> f.photo.snapshot().state == CapturePhoto.State.ERROR);
            check(f.photo.snapshot().preview == null, "bad preview exposed");
            f.invalid = false; f.photo.retake(); f.save(JPEG); f.ready();
        }
        // An unavailable cache directory and an Image release failure must not leave SAVING stuck.
        try (Fixture f = new Fixture()) {
            f.fresh(); Files.delete(f.dir); f.save(JPEG);
            until(() -> f.photo.snapshot().state == CapturePhoto.State.ERROR);
            Files.createDirectory(f.dir); f.photo.retake();
            check(f.photo.save(ByteBuffer.wrap(JPEG), () -> { throw new IllegalStateException("closed image"); }), "save rejected");
            until(() -> f.photo.snapshot().state == CapturePhoto.State.ERROR);
            check(f.dir.toFile().list().length == 0, "release failure leaked JPEG");
            f.photo.retake(); f.save(JPEG); f.ready();
        }
        // Preference persistence can fail after atomic publication: retry uses the same JPEG.
        try (Fixture f = new Fixture()) {
            f.fresh(); f.save(JPEG); f.ready(); f.refuseConfirm = true; f.photo.confirm();
            until(() -> f.photo.snapshot().state == CapturePhoto.State.READY && f.photo.snapshot().error);
            check(f.output.isFile() && !f.confirmed.get(), "confirmation failure lost photo");
            f.refuseConfirm = false; f.photo.confirm();
            until(() -> f.photo.snapshot().state == CapturePhoto.State.CONFIRMED);
        }
        // An already accepted confirmation completes even if the UI is destroyed meanwhile.
        try (Fixture f = new Fixture()) {
            f.fresh(); f.save(JPEG); f.ready();
            f.confirmEntered = new CountDownLatch(1); f.confirmResume = new CountDownLatch(1);
            f.photo.confirm(); await(f.confirmEntered); f.photo.close(); f.confirmResume.countDown();
            check(f.worker.awaitTermination(3, TimeUnit.SECONDS), "confirmation worker leak");
            check(f.confirmed.get() && f.output.isFile(), "confirmed photo removed on close");
        }
        // Process recreation loads only this request's saved basename, or its complete output.
        try (Fixture f = new Fixture()) {
            String saved = f.output.getName() + "-saved.jpg";
            Files.write(f.dir.resolve(saved), JPEG); f.photo.restore(saved); f.ready();
            check(f.photo.snapshot().file.getName().equals(saved), "review not restored");
            check(CapturePhoto.restoreFile(f.output, "../secret.jpg") == null, "path traversal");
            check(CapturePhoto.restoreFile(f.output, "camera-other.jpg") == null, "other request restored");
        }
        for (int[] size : new int[][]{{4000,3000},{3000,4000},{1,100000},{Integer.MAX_VALUE,Integer.MAX_VALUE},{640,480}}) {
            int sample = CapturePhoto.sampleSize(size[0], size[1], 2_000_000);
            long pixels = ((size[0]+(long)sample-1)/sample)*((size[1]+(long)sample-1)/sample);
            check(pixels <= 2_000_000 && (sample & (sample-1)) == 0, "preview memory bound");
        }
        try { CapturePhoto.sampleSize(-1, 2, 100); throw new AssertionError("invalid bounds accepted"); }
        catch (IOException expected) { }
        System.out.println("CapturePhotoTest passed: worker I/O, retention, cancellation, retake, retry, restore and preview budget");
    }
}

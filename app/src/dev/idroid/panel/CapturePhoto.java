// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** One capture request's serial disk/preview work; retained across Activity recreation. */
final class CapturePhoto<T> {
    enum State { LOADING, EMPTY, SAVING, READY, CONFIRMING, CONFIRMED, ERROR }
    interface Codec<T> {
        T decode(File file) throws IOException;
        void discard(T unused);
    }
    interface Owner {
        boolean confirmed();
        boolean confirm();
    }
    static final class Snapshot<T> {
        final State state;
        final File file;
        final T preview;
        final boolean error;
        Snapshot(State state, File file, T preview, boolean error) {
            this.state = state; this.file = file; this.preview = preview; this.error = error;
        }
    }

    private final File output;
    private final Codec<T> codec;
    private final Owner owner;
    private final Executor ui;
    private final ExecutorService worker;
    private State state = State.LOADING;
    private File file;
    private T preview;
    private boolean error, closed;
    private long generation;
    private Consumer<Snapshot<T>> listener;

    CapturePhoto(File output, Codec<T> codec, Owner owner, Executor ui) {
        this(output, codec, owner, ui, Executors.newSingleThreadExecutor(r -> new Thread(r, "camera-photo")));
    }

    CapturePhoto(File output, Codec<T> codec, Owner owner, Executor ui, ExecutorService worker) {
        this.output = output; this.codec = codec; this.owner = owner; this.ui = ui;
        this.worker = worker;
    }

    synchronized Snapshot<T> snapshot() { return new Snapshot<>(state, file, preview, error); }

    synchronized void attach(Consumer<Snapshot<T>> listener) {
        this.listener = listener;
        changed();
    }

    private void changed() {
        ui.execute(() -> {
            Consumer<Snapshot<T>> target;
            Snapshot<T> value;
            synchronized (this) { target = listener; value = snapshot(); }
            if (target != null) target.accept(value);
        });
    }

    void restore(String savedName) {
        final long token;
        synchronized (this) { token = generation; }
        worker.execute(() -> {
            try {
                if (owner.confirmed()) { confirmed(); return; }
                File saved = restoreFile(output, savedName);
                if (saved == null || !saved.isFile()) saved = output.isFile() ? output : null;
                if (saved != null) decode(token, saved);
                else {
                    synchronized (this) {
                        if (!current(token)) return;
                        state = State.EMPTY;
                    }
                    changed();
                }
            } catch (RuntimeException e) { failed(token, null); }
        });
    }

    /** Accepts the buffer without copying it; release runs on the worker before decoding. */
    synchronized boolean save(ByteBuffer jpeg, Runnable release) {
        if (closed || state != State.EMPTY) return false;
        state = State.SAVING; error = false;
        final long token = ++generation;
        worker.execute(() -> {
            File fresh = null;
            try {
                if (!current(token)) return;
                if (!jpeg.hasRemaining()) throw new IOException("empty JPEG");
                fresh = File.createTempFile(output.getName() + "-", ".jpg", output.getParentFile());
                try (FileOutputStream out = new FileOutputStream(fresh)) {
                    while (jpeg.hasRemaining()) out.getChannel().write(jpeg);
                    out.getFD().sync();
                }
            } catch (IOException | RuntimeException e) {
                if (fresh != null) fresh.delete();
                fresh = null;
                failed(token, null);
            } finally {
                try { release.run(); }
                catch (RuntimeException e) {
                    if (fresh != null) fresh.delete();
                    fresh = null;
                    failed(token, null);
                }
            }
            if (fresh != null) decode(token, fresh);
        });
        changed();
        return true;
    }

    private void decode(long token, File fresh) {
        T decoded = null;
        try {
            if (!current(token)) { fresh.delete(); return; }
            decoded = codec.decode(fresh);
            if (decoded == null) throw new IOException("invalid JPEG");
            boolean keep;
            synchronized (this) {
                keep = current(token);
                if (keep) { file = fresh; preview = decoded; state = State.READY; error = false; }
            }
            if (!keep) { codec.discard(decoded); fresh.delete(); return; }
            changed();
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            if (decoded != null) codec.discard(decoded);
            failed(token, fresh);
        }
    }

    private void failed(long token, File fresh) {
        boolean keep;
        synchronized (this) {
            keep = current(token);
            if (keep) { file = fresh; preview = null; state = State.ERROR; error = true; }
        }
        if (!keep) { if (fresh != null) fresh.delete(); return; }
        changed();
    }

    synchronized void retake() {
        if (closed || state == State.CONFIRMING || state == State.CONFIRMED) return;
        ++generation;
        File previous = file;
        file = null; preview = null; error = false; state = State.EMPTY;
        if (previous != null) worker.execute(() -> previous.delete());
        changed();
    }

    synchronized void confirm() {
        if (closed || state != State.READY) return;
        state = State.CONFIRMING; error = false;
        File accepted = file;
        worker.execute(() -> {
            try {
                if (!accepted.equals(output))
                    Files.move(accepted.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                synchronized (this) { file = output; }
                if (!owner.confirm()) throw new IOException("cannot confirm request");
                confirmed();
            } catch (IOException | RuntimeException e) {
                synchronized (this) { state = State.READY; error = true; }
                changed();
            }
        });
        changed();
    }

    private void confirmed() {
        synchronized (this) { state = State.CONFIRMED; error = false; }
        changed();
    }

    /** Close an ImageReader after any accepted Image has been written and released. */
    synchronized void releaseAfterWork(Runnable release) { worker.execute(release); }

    synchronized void close() {
        if (closed) return;
        closed = true; ++generation; listener = null;
        worker.execute(() -> {
            File abandoned;
            synchronized (this) { abandoned = file; preview = null; }
            // A user-confirmed save may finish after the Activity goes away.
            if (abandoned != null && !owner.confirmed()) abandoned.delete();
        });
        worker.shutdown();
    }

    private synchronized boolean current(long token) { return !closed && generation == token; }

    static File restoreFile(File output, String name) {
        if (name == null || !name.equals(new File(name).getName())) return null;
        if (!name.equals(output.getName()) && !(name.startsWith(output.getName() + "-")
                && name.endsWith(".jpg"))) return null;
        return new File(output.getParentFile(), name);
    }

    /** Power-of-two sampling bounded by pixels, including extreme aspect ratios. */
    static int sampleSize(int width, int height, int maxPixels) throws IOException {
        if (width <= 0 || height <= 0 || maxPixels <= 0) throw new IOException("invalid image dimensions");
        int sample = 1;
        while (((width + (long) sample - 1) / sample) * ((height + (long) sample - 1) / sample) > maxPixels) {
            if (sample == 1 << 30) throw new IOException("image dimensions too large");
            sample *= 2;
        }
        return sample;
    }
}

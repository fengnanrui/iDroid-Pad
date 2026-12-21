// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames, the panel's power
 * state and the motion sensors iOS wants come in, touches, button changes and the sensors'
 * samples (MotionSensors) go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    /** The port a system serves the link on unless another program has it (Kernel.panelPort). */
    static final int PORT = 27242;
    private static final int FRAME = 0x42464449;  // 'IDFB'
    static final int POWER = 0x57504449;  // 'IDPW': also the first thing a server sends
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = 0x30, USAGE_VOLUME_UP = 0xE9, USAGE_VOLUME_DOWN = 0xEA;
    /** A watch's Digital Crown, pressed (a phone's Home button). */
    static final int USAGE_HOME = 0x40;

    interface Listener {
        /** A frame: RGBA pixels valid until return. True if the software bitmap used it. */
        boolean onFrame(int width, int height, ByteBuffer pixels);
        void onPower(boolean on);
        /** How often iOS draws at most, a second: what this screen should refresh at. */
        void onRefreshRate(int hz);
        void onConnection(PanelLink source, boolean connected);
        void onDisplayRotation();
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;
    private final ArrayDeque<byte[]> outgoing = new ArrayDeque<>(); // guarded by this
    private volatile boolean running = true;
    private boolean started;
    private int port = PORT;
    private volatile Socket socket;
    private long touchTime;  // the time the server has for the touches and samples that follow
    private volatile boolean ringer = true;  // the ring/silent switch: at ring (ringer())
    private Thread reader, writer;

    PanelLink(Listener listener, android.content.Context context) {
        this.listener = listener;
        this.context = context;
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        sensors = new MotionSensors(context, this);
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void stop() {
        Socket s;
        Thread r, w;
        MotionSensors ms;
        synchronized (this) {
            running = false;
            s = socket;
            r = reader;
            w = writer;
            ms = sensors;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (r != null) r.interrupt();
        if (w != null) w.interrupt();
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    synchronized void touch(long nanos, int finger, int phase, float x, float y) {
        if (socket == null) return;
        boolean stamp = nanos != touchTime;
        ByteBuffer data = ByteBuffer.allocate(stamp ? 40 : 20).order(ByteOrder.LITTLE_ENDIAN);
        if (stamp) data.putInt(TIME).putLong(nanos).putLong(0);
        touchTime = nanos;
        send(data.putInt(TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y));
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    synchronized void sensor(long nanos, int sensor, float x, float y, float z) {
        // A stalled writer must not build a backlog of samples ahead of touches. The
        // orientation is sent only when it changes: never left out.
        if (sensor != MotionSensors.ORIENTATION && outgoing.size() > 8) return;
        time(nanos);
        send(packet(SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z));
    }

    void displayRotated() {
        listener.onDisplayRotation();
    }

    void syncDisplayRotation() {
        MotionSensors motion;
        synchronized (this) { motion = sensors; }
        if (motion != null) motion.reportDisplayRotation(true);
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    synchronized void deviceMotion(long nanos, float[] m) {
        if (outgoing.size() > 8) return;
        time(nanos);
        ByteBuffer b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION);
        for (float v : m) b.putFloat(v);
        send(b.putInt(0));
    }

    private void time(long nanos) {
        if (nanos != touchTime) {
            touchTime = nanos;
            send(packet(TIME).putLong(nanos).putLong(0));
        }
    }

    void key(int usage, boolean down) {
        send(packet(KEY).putInt(0x0C).putInt(usage).putInt(down ? 1 : 0).putInt(0));
    }

    /** The ring/silent switch's position: at ring, or at silent. Each new server is told it. */
    void ringer(boolean ring) {
        ringer = ring;
        sendRinger();
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(ringer ? 1 : 0).putInt(0));
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units: positive scrolls down. */
    void wheel(float turn) {
        send(packet(WHEEL).putFloat(turn).putInt(0).putInt(0).putInt(0));
    }

    private static ByteBuffer packet(int magic) {
        return ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic);
    }

    private synchronized void send(ByteBuffer packet) {
        if (socket == null) return;
        outgoing.addLast(packet.array());
        notify();
    }

    // Keep the staging buffer across software frames. On GPU handoff it can go:
    // any late packets (including the first on reconnect) reuse it only until GC.
    private volatile ByteBuffer frameBuffer;
    private WeakReference<ByteBuffer> spare = new WeakReference<>(null);

    void releaseFrameBuffer() {
        frameBuffer = null;
    }

    private void readFrame(DataInputStream in, int width, int height) throws IOException {
        int size = width * height * 4;
        ByteBuffer pixels = frameBuffer;
        if (pixels == null) pixels = spare.get();
        if (pixels == null || pixels.capacity() != size) {
            pixels = ByteBuffer.allocate(size);
            spare = new WeakReference<>(pixels);
        }
        // Only the reader touches the bytes. Publish before the callback so a
        // concurrent handoff can drop the cache without interrupting this read.
        frameBuffer = pixels;
        in.readFully(pixels.array(), 0, size);
        pixels.rewind();
        if (!listener.onFrame(width, height, pixels)) releaseFrameBuffer();
    }

    private void readLoop() {
        byte[] header = new byte[16];
        while (running) {
            boolean notified = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    outgoing.clear();
                    touchTime = 0;
                    socket = s;
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0));
                sendRinger();
                sensors.connected();
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
                    } else if (magic == SENSOR_RATE) {
                        sensors.rate(a, b);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        readFrame(in, a, b);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                releaseFrameBuffer();
                sensors.off();
                synchronized (this) {
                    socket = null;
                    outgoing.clear();
                }
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void writeLoop() {
        byte[] batch = new byte[4096];
        while (running) {
            try {
                Socket connection;
                int length = 0;
                synchronized (this) {
                    while (running && outgoing.isEmpty()) wait();
                    if (!running) return;
                    connection = socket;
                    // Android batches historical samples. Send what is already queued
                    // as one write without waiting for more samples.
                    for (byte[] next; (next = outgoing.peekFirst()) != null && next.length <= batch.length - length;) {
                        outgoing.removeFirst();
                        System.arraycopy(next, 0, batch, length, next.length);
                        length += next.length;
                    }
                }
                connection.getOutputStream().write(batch, 0, length);
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                // The reader notices the broken connection and reconnects.
            }
        }
    }
}

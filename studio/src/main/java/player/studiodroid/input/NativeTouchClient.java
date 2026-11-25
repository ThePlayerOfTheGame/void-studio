package player.studiodroid.input;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/** Private loopback transport to our Studio DLL. Never performs network I/O on the UI thread. */
public final class NativeTouchClient {
    static final int PORT = 8792, MAGIC = 0x31544453, PACKET_SIZE = 280;
    private final int port;
    private static final int MAX_QUEUE = 64;
    private final Object lock = new Object();
    private final ArrayDeque<Frame> queue = new ArrayDeque<>();
    private String token = "";
    private int configuration, epoch;
    private boolean enabled, connected, gestureAllowed;
    private Socket socket;
    private Thread thread;
    private Frame current = Frame.empty(0, 1, 1);

    NativeTouchClient() { this(PORT); }
    NativeTouchClient(int port) { this.port = port; }

    static final class Frame {
        final int epoch, mask;
        final float width, height;
        final float[] points;
        final boolean motion;

        private static final float[] EMPTY_POINTS = new float[64];

        Frame(int epoch, int mask, float width, float height, float[] points) {
            this(epoch, mask, width, height, points, false);
        }

        Frame(int epoch, int mask, float width, float height, float[] points, boolean motion) {
            this.epoch = epoch; this.mask = mask;
            this.width = width; this.height = height;
            this.points = points == EMPTY_POINTS ? EMPTY_POINTS : points.clone();
            this.motion = motion;
        }

        static Frame empty(int epoch, float width, float height) {
            return new Frame(epoch, 0, Math.max(1, width), Math.max(1, height), EMPTY_POINTS);
        }

        boolean sameLifetime(Frame other) {
            return epoch == other.epoch && mask == other.mask
                    && width == other.width && height == other.height;
        }

        void encodeInto(int sequence, ByteBuffer bytes) {
            bytes.clear();
            bytes.putInt(MAGIC).putInt(sequence).putInt(epoch).putInt(mask).putFloat(width).putFloat(height);
            for (float point : points) bytes.putFloat(point);
        }

        byte[] encode(int sequence) {
            ByteBuffer bytes = ByteBuffer.allocate(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            encodeInto(sequence, bytes);
            return bytes.array();
        }
    }

    void configure(boolean enable, String nextToken) {
        if (nextToken == null || !nextToken.matches("[0-9a-f]{64}")) enable = false;
        Socket old;
        synchronized (lock) {
            if (enabled == enable && token.equals(enable ? nextToken : "")) return;
            enabled = enable; token = enable ? nextToken : ""; configuration++;
            connected = gestureAllowed = false;
            queue.clear(); current = Frame.empty(++epoch, 1, 1);
            old = socket; socket = null;
            if (enable && thread == null) {
                thread = new Thread(this::run, "Studio native touch");
                thread.setDaemon(true);
                thread.start();
            }
            lock.notifyAll();
        }
        close(old);   // Also wakes a blocked read/handshake on the worker.
    }

    boolean beginGesture(float width, float height) {
        synchronized (lock) {
            if (!connected) return false;
            gestureAllowed = true;
            current = Frame.empty(++epoch, width, height);
            enqueue(current);
            return true;
        }
    }

    boolean submit(int mask, float width, float height, float[] points) {
        Socket failed = null;
        synchronized (lock) {
            // A reconnect must NOT resurrect fingers that were down before the connection failed.
            if (!connected || !gestureAllowed) return false;
            if (points.length != 64 || !Float.isFinite(width) || !Float.isFinite(height)
                    || width <= 0 || height <= 0 || width > 16384 || height > 16384) return false;
            for (int id = 0; id < 32; id++) if ((mask & (1 << id)) != 0) {
                float x = points[id * 2], y = points[id * 2 + 1];
                if (!Float.isFinite(x) || !Float.isFinite(y) || x < 0 || y < 0 || x > width || y > height)
                    return false;
            }
            boolean motion = current.mask == mask && current.epoch == epoch
                    && current.width == width && current.height == height;
            current = new Frame(epoch, mask, width, height, points, motion);
            enqueue(current);
            if (queue.size() > MAX_QUEUE) {
                // Preserve transitions, never play a long backlog of stale presses/releases.
                // Closing the socket makes the DLL release everything it owns.
                connected = gestureAllowed = false;
                queue.clear(); current = Frame.empty(++epoch, width, height);
                failed = socket;
            }
        }
        close(failed);
        return failed == null;
    }

    private void enqueue(Frame frame) {  // lock held
        // The first DOWN's position matters for hit testing. Only coalesce actual motion;
        // never replace an unsent DOWN with a later position in the same contact lifetime.
        if (frame.motion && !queue.isEmpty() && queue.peekLast().motion
                && queue.peekLast().sameLifetime(frame)) queue.removeLast();
        queue.addLast(frame);
        lock.notifyAll();
    }

    void cancel() {
        synchronized (lock) {
            gestureAllowed = false;
            queue.clear();
            current = Frame.empty(++epoch, current.width, current.height);
            if (connected) enqueue(current);
        }
    }

    boolean ready() { synchronized (lock) { return connected; } }

    private static void close(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private static void response(DataInputStream input, int expected, byte[] buf, ByteBuffer reply) throws IOException {
        input.readFully(buf);
        reply.clear();
        if (reply.getInt() != MAGIC || reply.getInt() != expected)
            throw new IOException("Native touch handshake/sequence mismatch");
    }

    private void run() {
        ByteBuffer packetBuf = ByteBuffer.allocate(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        byte[] replyBytes = new byte[8];
        ByteBuffer replyBuf = ByteBuffer.wrap(replyBytes).order(ByteOrder.LITTLE_ENDIAN);
        while (true) {
            Socket transport = null;
            int generation;
            String nonce;
            synchronized (lock) {
                while (!enabled) try { lock.wait(); } catch (InterruptedException ignored) { }
                generation = configuration; nonce = token;
            }
            try {
                transport = new Socket();
                synchronized (lock) {
                    if (!enabled || generation != configuration) { close(transport); continue; }
                    socket = transport;
                }
                transport.setTcpNoDelay(true);
                transport.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                transport.setSoTimeout(450);
                DataInputStream input = new DataInputStream(transport.getInputStream());
                byte[] hello = new byte[68];
                System.arraycopy("SDT1".getBytes(StandardCharsets.US_ASCII), 0, hello, 0, 4);
                System.arraycopy(nonce.getBytes(StandardCharsets.US_ASCII), 0, hello, 4, 64);
                transport.getOutputStream().write(hello);
                response(input, 0, replyBytes, replyBuf);
                synchronized (lock) {
                    if (!enabled || generation != configuration) continue;
                    queue.clear(); current = Frame.empty(++epoch, current.width, current.height);
                    gestureAllowed = false; connected = true;
                    lock.notifyAll();
                }
                int sequence = 0;
                long sentAt = 0;
                while (true) {
                    Frame frame;
                    synchronized (lock) {
                        if (!enabled || generation != configuration || !connected) break;
                        long interval = current.mask != 0 ? 100 : 200;
                        long wait = interval - (System.nanoTime() / 1000000 - sentAt);
                        if (queue.isEmpty() && wait > 0) {
                            try { lock.wait(wait); } catch (InterruptedException ignored) { }
                            continue;
                        }
                        frame = queue.isEmpty() ? current : queue.removeFirst();
                    }
                    frame.encodeInto(++sequence, packetBuf);
                    transport.getOutputStream().write(packetBuf.array(), 0, PACKET_SIZE);
                    response(input, sequence, replyBytes, replyBuf);
                    sentAt = System.nanoTime() / 1000000;
                }
            } catch (IOException | RuntimeException ignored) {
                // Native watchdog/socket-close is the independent release path.
            } finally {
                close(transport);
                synchronized (lock) {
                    if (generation == configuration) {
                        socket = null; connected = gestureAllowed = false;
                        queue.clear(); current = Frame.empty(++epoch, current.width, current.height);
                        try { lock.wait(250); } catch (InterruptedException ignored) { }
                    }
                }
            }
        }
    }
}

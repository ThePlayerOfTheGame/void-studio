package com.termux.x11.input;

/** Strict contact ownership. Hover/late moves must never create a new held finger. */
public final class TouchContactState {
    public static final int BEGIN = 18, UPDATE = 19, END = 20;

    public interface Sink {
        void send(int action, int id, int x, int y);
    }

    private final Sink sink;
    private final boolean[] held = new boolean[32];
    private final int[] x = new int[32], y = new int[32];

    public TouchContactState(Sink sink) {
        this.sink = sink;
    }

    private boolean valid(int id) {
        return id >= 0 && id < held.length;
    }

    public void begin(int id, int px, int py) {
        if (!valid(id)) return;
        if (held[id]) end(id, x[id], y[id]);
        x[id] = px;
        y[id] = py;
        held[id] = true;
        sink.send(BEGIN, id, px, py);
    }

    public void move(int id, int px, int py) {
        if (!valid(id) || !held[id]) return;
        x[id] = px;
        y[id] = py;
        sink.send(UPDATE, id, px, py);
    }

    public void end(int id, int px, int py) {
        if (!valid(id) || !held[id]) return;
        held[id] = false;
        sink.send(END, id, px, py);
    }

    public void retain(int presentIds) {
        for (int id = 0; id < held.length; id++)
            if (held[id] && (presentIds & (1 << id)) == 0)
                end(id, x[id], y[id]);
    }

    public void cancel() {
        retain(0);
    }
}

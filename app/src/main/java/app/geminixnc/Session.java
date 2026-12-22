package app.geminixnc;

import java.util.*;

/**
 * Runs one Bluetooth operation at a time on an open connection. No Android classes, so it can be tested off-device.
 * Writes only to: MODE, GAIN, INDEX and APPLY, in the forms the Devialet app itself uses, and only when asked:
 * opening a connection reads the mode and the EQ and changes nothing.
 */
final class Session {
    static UUID id(String s) { return UUID.fromString("0000" + s + "-0000-0000-6465-7669616c6574"); }
    static final UUID SERVICE = id("d805"), MODE = id("da03"), GAIN = id("da05"), INDEX = id("da10"), APPLY = id("da0b");

    interface Link {
        boolean write(UUID c, byte[] v);
        boolean read(UUID c);
    }
    interface Host {
        void note(String s);
        void started();                      // an operation was sent; start its timeout
        void modeResult(int asked, int reported);   // asked is -1 for a plain readout
        void eqChanged();
        void eqProblem(String why);
        void idle();
        void broken(String why);
    }

    private static final class Op {
        final UUID c; final byte[] v; final int kind, band; final float expect;
        Op(UUID c, byte[] v, int kind, int band, float expect) { this.c = c; this.v = v; this.kind = kind; this.band = band; this.expect = expect; }
    }
    private static final int PLAIN = 0, MODE_CHECK = 1, LOAD = 2, CHECK = 3, OPEN = 4, CLOSE = 5;

    final Link link; final Host host; final boolean hasEq;
    final float[] target = new float[6];
    boolean eqKnown;                         // target holds real values
    boolean txOpen;                          // a multi-band update was started but not finished
    private final ArrayDeque<Op> queue = new ArrayDeque<Op>();
    private Op now;
    private int want = -1;
    private boolean ask, load, all;
    private final boolean[] dirty = new boolean[6];
    private final float[] got = new float[6];

    Session(Link link, Host host, boolean hasEq, boolean txOpen) {
        this.link = link; this.host = host; this.hasEq = hasEq; this.txOpen = txOpen && hasEq;
    }

    // ---- requests ----
    void setMode(int m) { want = m; pump(); }
    void readMode() { ask = true; pump(); }
    void loadEq() { if (hasEq) load = true; pump(); }
    void setAll(float[] v) {
        if (!hasEq || !eqKnown) return;
        for (int i = 0; i < 6; i++) target[i] = Eq.snap(v[i]);
        all = true; pump();
    }
    void setBand(int b, float db) {
        if (!hasEq || !eqKnown) return;
        target[b] = Eq.snap(db); dirty[b] = true; pump();
    }
    boolean busy() { return now != null || !queue.isEmpty() || pending(); }
    private boolean pending() {
        if (want >= 0 || ask || load || all || txOpen) return true;
        for (boolean d : dirty) if (d) return true;
        return false;
    }

    // ---- engine ----
    private void add(UUID c, byte[] v, int kind, int band, float expect) { queue.add(new Op(c, v, kind, band, expect)); }
    private static byte[] b(int v) { return new byte[]{(byte) v}; }
    private void readBand(int i, int kind, float expect) {
        add(INDEX, b(i), PLAIN, i, 0);
        add(GAIN, null, kind, i, expect);
    }

    private void plan() {
        if (txOpen) add(APPLY, b(0), CLOSE, 0, 0);
        else if (want >= 0) {
            add(MODE, b(want), PLAIN, 0, want);
            add(MODE, null, MODE_CHECK, 0, want);
            want = -1;
        } else if (ask) {
            ask = false;
            add(MODE, null, MODE_CHECK, 0, -1);
        } else if (load) {
            load = false;
            for (int i = 0; i < 6; i++) readBand(i, LOAD, 0);
        } else if (all) {
            all = false;
            Arrays.fill(dirty, false);
            add(APPLY, b(1), OPEN, 0, 0);
            for (int i = 0; i < 6; i++) add(GAIN, Eq.encode(i, target[i]), PLAIN, i, 0);
            add(APPLY, b(0), CLOSE, 0, 0);
            for (int i = 0; i < 6; i++) readBand(i, CHECK, target[i]);
        } else for (int i = 0; i < 6; i++) if (dirty[i]) {
            dirty[i] = false;
            add(GAIN, Eq.encode(i, target[i]), PLAIN, i, 0);
            readBand(i, CHECK, target[i]);
            return;
        }
    }

    private void pump() {
        if (now != null) return;
        if (queue.isEmpty()) plan();
        now = queue.poll();
        if (now == null) { host.idle(); return; }
        if (now.kind == OPEN) txOpen = true;
        boolean ok = now.v == null ? link.read(now.c) : link.write(now.c, now.v);
        if (!ok) { host.broken("couldn't send"); return; }
        host.started();
    }

    void onWrite(UUID c, int status) {
        if (now == null || now.v == null || !now.c.equals(c)) return;
        Op o = now; now = null;
        if (o.kind == CLOSE) txOpen = false;
        if (status != 0) refused(o, status);
        pump();
    }

    void onRead(UUID c, int status, byte[] v) {
        if (now == null || now.v != null || !now.c.equals(c)) return;
        Op o = now; now = null;
        if (status != 0) { refused(o, status); pump(); return; }
        if (o.kind == MODE_CHECK) {
            host.modeResult((int) o.expect, v == null || v.length == 0 ? -1 : v[0]);
        } else {
            float db = Eq.decode(o.band, v);
            if (Float.isNaN(db)) {
                queue.clear();
                host.eqProblem("Unexpected EQ reply for " + Eq.label(o.band));
            } else if (o.kind == LOAD) {
                got[o.band] = db;
                if (o.band == 5) {
                    for (int i = 0; i < 6; i++) if (!all && !dirty[i]) target[i] = got[i];  // keep newer taps
                    eqKnown = true;
                    host.note("EQ read: " + show(got));
                    host.eqChanged();
                }
            } else if (Math.abs(db - o.expect) > 0.01f) {
                queue.clear();
                load = true;                 // show what the earbuds really have
                host.eqProblem(Eq.label(o.band) + " reads " + Eq.db(db) + ", not " + Eq.db(o.expect));
            } else if (queue.isEmpty()) {
                host.note("EQ confirmed: " + show(target));
                host.eqChanged();
            }
        }
        pump();
    }

    private void refused(Op o, int status) {
        queue.clear();                       // if a multi-band update is open, plan() closes it next
        if (o.c.equals(MODE)) host.modeResult((int) o.expect, -1);   // -1 if the readout itself was refused
        else host.eqProblem("EQ change refused, code " + status);
    }

    static String show(float[] v) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 6; i++) s.append(i == 0 ? "" : " / ").append(String.format(Locale.US, "%.1f", v[i] == 0 ? 0f : v[i]));
        return s.toString();
    }
}

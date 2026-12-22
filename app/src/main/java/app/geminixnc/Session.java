package app.geminixnc;

import java.util.*;

/**
 * Runs one Bluetooth operation at a time on an open connection. No Android classes, so it can be tested off-device.
 * Writes only to: MODE, GAIN, INDEX and APPLY, in the forms the Devialet app itself uses, and only when asked:
 * opening a connection reads the mode, the battery levels and the EQ and changes nothing (enabling battery
 * notifications is a standard descriptor write that the Devialet app does too).
 */
final class Session {
    static UUID id(String s) { return UUID.fromString("0000" + s + "-0000-0000-6465-7669616c6574"); }
    static final UUID SERVICE = id("d805"), MODE = id("da03"), GAIN = id("da05"), INDEX = id("da10"), APPLY = id("da0b");
    static final UUID BATTERY = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");   // standard Battery Level, uint8 percent
    static final UUID[] PARTS = {id("d801"), id("d802"), id("d803")};                     // left earbud, right earbud, case
    static final UUID CASE_STATUS = id("da0f");   // in the case service; bit0 right docked, bit1 left docked, bit2/3 charging, bit4 case charging
    static final String[] PART_NAMES = {"L", "R", "Case"};

    interface Link {
        boolean write(UUID c, byte[] v);
        boolean read(UUID c);
        boolean read(UUID service, UUID c);
        boolean subscribe(UUID service, UUID c);   // false: not offered; the session just moves on
    }
    interface Host {
        void note(String s);
        void started();                      // an operation was sent; start its timeout
        void modeResult(int asked, int reported);   // asked is -1 for a plain readout
        void modeChanged(int reported);             // the earbuds switched mode on their own (case, gestures, other app)
        void eqChanged();
        void eqProblem(String why);
        void battery(int part, int level);   // part: index into PARTS, or 3 for the case-status bits; -1 for unknown
        void idle();
        void broken(String why);
    }

    private static final class Op {
        final UUID svc, c; final byte[] v; final int kind, band; final float expect;
        Op(UUID svc, UUID c, byte[] v, int kind, int band, float expect) { this.svc = svc; this.c = c; this.v = v; this.kind = kind; this.band = band; this.expect = expect; }
    }
    private static final int PLAIN = 0, MODE_CHECK = 1, LOAD = 2, CHECK = 3, OPEN = 4, CLOSE = 5, BATT = 6, SUB = 7;
    /** The earbuds apply a mode about a quarter of a second after the write and then notify. Reads in between show the
     *  old value, so a readback is retried this many times unless the notification arrives first. */
    static final int MODE_RETRIES = 40;

    final Link link; final Host host; final boolean hasEq;
    final float[] target = new float[6];
    boolean eqKnown;                         // target holds real values
    boolean txOpen;                          // a multi-band update was started but not finished
    private final ArrayDeque<Op> queue = new ArrayDeque<Op>();
    private Op now;
    private int want = -1, modeWant = -1;   // modeWant: mode written and not yet confirmed
    private boolean ask, load, all, batt, modeSubbed;
    private final boolean[] watch = new boolean[3];
    private final boolean[] dirty = new boolean[6];
    private final float[] got = new float[6];

    Session(Link link, Host host, boolean hasEq, boolean txOpen) {
        this.link = link; this.host = host; this.hasEq = hasEq; this.txOpen = txOpen && hasEq;
    }

    // ---- requests ----
    void setMode(int m) { want = m; pump(); }
    void readMode() { ask = true; pump(); }
    /** Read each present part's battery once and subscribe to its changes; absent parts are reported unknown. */
    void watchBattery(boolean left, boolean right, boolean casing) {
        watch[0] = left; watch[1] = right; watch[2] = casing;
        for (int i = 0; i < 3; i++) if (!watch[i]) host.battery(i, -1);
        if (!casing) host.battery(3, -1);
        batt = left || right || casing; pump();
    }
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
        if (want >= 0 || ask || batt || load || all || txOpen) return true;
        for (boolean d : dirty) if (d) return true;
        return false;
    }

    // ---- engine ----
    private void add(UUID c, byte[] v, int kind, int band, float expect) { queue.add(new Op(null, c, v, kind, band, expect)); }
    private static byte[] b(int v) { return new byte[]{(byte) v}; }
    private void readBand(int i, int kind, float expect) {
        add(INDEX, b(i), PLAIN, i, 0);
        add(GAIN, null, kind, i, expect);
    }

    private void plan() {
        if (txOpen) { add(APPLY, b(0), CLOSE, 0, 0); return; }
        if (!modeSubbed) { modeSubbed = true; queue.add(new Op(SERVICE, MODE, null, SUB, 0, 0)); }
        if (want >= 0) {
            add(MODE, b(want), PLAIN, 0, want);
            add(MODE, null, MODE_CHECK, MODE_RETRIES, want);   // band = retries left
            modeWant = want; want = -1;
        } else if (ask) {
            ask = false;
            add(MODE, null, MODE_CHECK, 0, -1);
        } else if (batt) {
            batt = false;
            for (int i = 0; i < 3; i++) if (watch[i]) {
                queue.add(new Op(PARTS[i], BATTERY, null, BATT, i, 0));
                queue.add(new Op(PARTS[i], BATTERY, null, SUB, i, 0));
            }
            if (watch[2]) {                  // the case level is only current while a bud is docked
                queue.add(new Op(PARTS[2], CASE_STATUS, null, BATT, 3, 0));
                queue.add(new Op(PARTS[2], CASE_STATUS, null, SUB, 3, 0));
            }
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
        if (now.kind == SUB) {
            if (!link.subscribe(now.svc, now.c)) { now = null; pump(); } else host.started();
            return;
        }
        boolean ok = now.v != null ? link.write(now.c, now.v) : now.svc != null ? link.read(now.svc, now.c) : link.read(now.c);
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

    void onDescriptorWrite(UUID c, int status) {
        if (now == null || now.kind != SUB || !now.c.equals(c)) return;
        now = null;                          // a refused subscription only means no live updates
        pump();
    }

    void onNotify(UUID service, UUID c, byte[] v) {
        if (MODE.equals(c) && SERVICE.equals(service)) {
            int m = level(v);
            if (modeWant < 0) host.modeChanged(m);
            else if (m == modeWant) {        // confirmed; drop the readback retries
                int asked = modeWant; modeWant = -1;
                queue.removeIf(new java.util.function.Predicate<Op>() { @Override public boolean test(Op o) { return o.kind == MODE_CHECK; } });
                host.modeResult(asked, m);
            }
            return;
        }
        if (CASE_STATUS.equals(c) && PARTS[2].equals(service)) host.battery(3, level(v));
        if (!BATTERY.equals(c)) return;
        for (int i = 0; i < 3; i++) if (PARTS[i].equals(service)) host.battery(i, level(v));
    }
    private static int level(byte[] v) { return v == null || v.length == 0 ? -1 : v[0] & 255; }

    void onRead(UUID c, int status, byte[] v) {
        if (now == null || now.v != null || now.kind == SUB || !now.c.equals(c)) return;
        Op o = now; now = null;
        if (status != 0) { refused(o, status); pump(); return; }
        if (o.kind == BATT) {
            host.battery(o.band, level(v));
        } else if (o.kind == MODE_CHECK) {
            int m = level(v), asked = (int) o.expect;
            if (asked < 0) host.modeResult(-1, m);                       // plain readout
            else if (modeWant < 0) { }                                   // already confirmed by a notification
            else if (m == asked || o.band == 0) { modeWant = -1; host.modeResult(asked, m); }
            else add(MODE, null, MODE_CHECK, o.band - 1, asked);         // not applied yet; ask again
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
        if (o.kind == BATT) { host.battery(o.band, -1); return; }    // a bud in the case, say; carry on
        queue.clear();                       // if a multi-band update is open, plan() closes it next
        if (o.c.equals(MODE)) { modeWant = -1; host.modeResult((int) o.expect, -1); }   // -1 if the readout itself was refused
        else host.eqProblem("EQ change refused, code " + status);
    }

    static String show(float[] v) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 6; i++) s.append(i == 0 ? "" : " / ").append(String.format(Locale.US, "%.1f", v[i] == 0 ? 0f : v[i]));
        return s.toString();
    }
}

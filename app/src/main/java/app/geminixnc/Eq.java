package app.geminixnc;

import java.util.Locale;

/** Equalizer format used by the Devialet app: gain as int16 (1/256 dB) then frequency as uint16, little-endian. */
final class Eq {
    static final int[] HZ = {80, 125, 400, 1250, 4000, 8000};
    static final String[] NAMES = {"Flat", "News", "Bass", "Treble", "Dynamic", "Low-mid"};
    static final float[][] PRESETS = {
            {0, 0, 0, 0, 0, 0},
            {0, 2.5f, 4, 4, 0, 0},
            {5, 4, 2.5f, -0.5f, 1, -1},
            {0, 0, 0, -1, 1, 5.5f},
            {5.5f, -1, -1, -2, -1, 5.5f},
            {-1.5f, 4, 2.5f, -1.5f, 0.5f, 1.5f}};
    static final float MAX = 6;

    /** Limits to the range and 0.5 dB steps the Devialet app uses. */
    static float snap(float db) { return Math.max(-MAX, Math.min(MAX, Math.round(db * 2) / 2f)); }

    static byte[] encode(int band, float db) {
        int g = Math.round(snap(db) * 256), f = HZ[band];
        return new byte[]{(byte) g, (byte) (g >> 8), (byte) f, (byte) (f >> 8)};
    }

    /** Returns the gain, or NaN if the reply isn't for this band. */
    static float decode(int band, byte[] v) {
        if (v == null || v.length != 4) return Float.NaN;
        int f = (v[2] & 255) | (v[3] & 255) << 8;
        return f != HZ[band] ? Float.NaN : (short) ((v[0] & 255) | (v[1] & 255) << 8) / 256f;
    }

    static boolean same(float[] a, float[] b) {
        if (a == null || b == null) return false;
        for (int i = 0; i < 6; i++) if (Math.abs(a[i] - b[i]) > 0.01f) return false;
        return true;
    }

    static String label(int band) { return HZ[band] < 1000 ? HZ[band] + " Hz" : (HZ[band] == 1250 ? "1.25" : "" + HZ[band] / 1000) + " kHz"; }
    static String db(float v) { return String.format(Locale.US, "%+.1f dB", v == 0 ? 0f : v); }
}

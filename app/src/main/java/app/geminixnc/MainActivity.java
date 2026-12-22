package app.geminixnc;

import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.content.res.Configuration;
import android.os.*;
import android.view.*;
import android.webkit.*;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Noise mode (including the hidden "off") and equalizer for Devialet Gemini II earbuds.
 * While the buds are connected for audio it uses GATT over classic Bluetooth, as the Devialet app does.
 */
public class MainActivity extends Activity implements Session.Link, Session.Host {
    static final int DEVIALET = 0x0258, MIN_RSSI = -75;
    static final String[] NAMES = {"Cancellation", "Off", "Transparency"};
    static final long CONNECT_MS = 12000, OP_MS = 5000, SCAN_MS = 90000, CLOSE_MS = 4000;
    static final String A2DP_CHANGED = BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED;

    final Handler ui = new Handler(Looper.getMainLooper());      // Bluetooth steps; cleared whenever a connection ends
    final Handler taps = new Handler(Looper.getMainLooper());    // screen input; never cleared
    final LinkedList<String> lines = new LinkedList<String>();
    String status = "Starting", hint = "", eqHint = "";
    WebView web;
    boolean pageReady;
    SharedPreferences prefs;
    BluetoothAdapter adapter;
    BluetoothDevice bonded;
    BluetoothGatt gatt;
    BluetoothLeScanner scanner;
    Session session;
    int want = -1;                       // mode you tapped and the earbuds haven't confirmed yet
    int mode = -1;                       // mode the earbuds last reported
    int run = 0, audioRetries;
    boolean overAudio, asked, visible, closing, txOpen;

    // ---- screen ----
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("p", 0);
        BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = m == null ? null : m.getAdapter();

        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return true; }   // stay on the bundled page
        });
        web.addJavascriptInterface(new Bridge(), "App");
        setContentView(web);
        theme();
        web.loadUrl("file:///android_asset/index.html");
        try { registerReceiver(audioChanged, new IntentFilter(A2DP_CHANGED)); }
        catch (RuntimeException e) { note("Can't watch for connections"); }
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(audioChanged); } catch (RuntimeException ignored) { }
        pageReady = false;
        web.destroy();
        super.onDestroy();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        audioRetries = 0;
        if (closing && gatt != null) closing = false;   // still finishing; pick up where it was
        else begin();
    }

    @Override protected void onStop() {
        visible = false;
        if (session != null && gatt != null && session.busy()) {   // let an update finish first
            closing = true;
            final int me = run;
            ui.postDelayed(new Runnable() { @Override public void run() { if (me == run && closing) stopAll(); } }, CLOSE_MS);
        } else stopAll();
        super.onStop();
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); theme(); }

    /** What the page can ask for. Calls arrive on another thread. */
    final class Bridge {
        void go(final Runnable r) { taps.post(r); }
        @JavascriptInterface public void ready() { go(new Runnable() { @Override public void run() { pageReady = true; theme(); paint(); } }); }
        @JavascriptInterface public void mode(final int m) { go(new Runnable() { @Override public void run() { if (m >= 0 && m < 3) pick(m); } }); }
        @JavascriptInterface public void band(final int b, final double db) { go(new Runnable() { @Override public void run() {
            if (b < 0 || b > 5 || session == null || !session.eqKnown) { paint(); return; }
            session.setBand(b, (float) db);
            remember();
            paint();
        } }); }
        @JavascriptInterface public void curve(final String eq) { go(new Runnable() { @Override public void run() { apply(parse(eq)); } }); }
        @JavascriptInterface public void restore() { go(new Runnable() { @Override public void run() { apply(lastEq()); } }); }
        @JavascriptInterface public void save(final String name, final String eq) { go(new Runnable() { @Override public void run() {
            float[] v = parse(eq);
            if (v != null && !name.isEmpty()) store(name, v);
        } }); }
        @JavascriptInterface public void remove(final String name) { go(new Runnable() { @Override public void run() { store(name, null); } }); }
    }

    void pick(int m) {
        want = mode = m;
        audioRetries = 0;
        if (session != null && gatt != null) { say("Switching to " + NAMES[m], ""); session.setMode(m); }
        else begin();
    }

    /** Light or dark to match the phone. Colors match --bg in style.css. */
    void theme() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int bg = dark ? Color.rgb(31, 31, 31) : Color.WHITE;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        web.setBackgroundColor(bg);
        web.setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10 /* light navigation bar */);
        if (pageReady) web.evaluateJavascript("theme(" + !dark + ")", null);
    }

    JSONObject entry(String name, float[] v) throws JSONException { return new JSONObject().put("name", name).put("eq", json(v)); }

    void paint() {
        boolean ready = session != null && gatt != null && session.eqKnown;
        if (!ready) eqHint = "Available while the earbuds are connected for audio.";
        if (!pageReady) return;
        try {
            JSONArray built = new JSONArray(), mine = new JSONArray();
            for (int i = 0; i < 6; i++) built.put(entry(Eq.NAMES[i], Eq.PRESETS[i]));
            JSONObject all = saved();
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String n = it.next();
                float[] v = curve(all.optJSONArray(n));
                if (v != null) mine.put(entry(n, v));
            }
            StringBuilder text = new StringBuilder();
            for (String l : lines) text.append(l).append('\n');
            float[] last = lastEq();
            JSONObject o = new JSONObject().put("status", status).put("hint", hint).put("eqHint", eqHint).put("mode", mode)
                    .put("ready", ready).put("eq", json(ready ? session.target : Eq.PRESETS[0])).put("presets", built).put("mine", mine)
                    .put("last", ready && last != null && !Eq.same(session.target, last)).put("log", text.toString());
            // JSON may hold two line separators that older JavaScript rejects
            web.evaluateJavascript("render(" + o.toString().replace("\u2028", " ").replace("\u2029", " ") + ")", null);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    @Override public void note(String s) {
        lines.addFirst(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s);
        if (lines.size() > 60) lines.removeLast();
        paint();
    }
    void say(String s, String h) { status = s; hint = h; note(s); }

    // ---- EQ curves ----
    void apply(float[] v) {
        if (v == null || session == null || !session.eqKnown) return;
        session.setAll(v);
        remember();
        paint();
    }
    JSONArray json(float[] v) {
        JSONArray a = new JSONArray();
        try { for (float f : v) a.put((double) f); } catch (JSONException ignored) { }
        return a;
    }
    float[] curve(JSONArray a) {
        if (a == null || a.length() != 6) return null;
        float[] v = new float[6];
        for (int i = 0; i < 6; i++) v[i] = Eq.snap((float) a.optDouble(i, 0));
        return v;
    }
    void remember() { prefs.edit().putString("last", json(session.target).toString()).apply(); }
    float[] lastEq() {
        return parse(prefs.getString("last", ""));
    }
    float[] parse(String s) {
        try { return curve(new JSONArray(s)); } catch (JSONException e) { return null; }
    }
    JSONObject saved() {
        try { return new JSONObject(prefs.getString("mine", "{}")); } catch (JSONException e) { return new JSONObject(); }
    }
    void store(String name, float[] v) {
        JSONObject all = saved();
        try { if (v == null) all.remove(name); else all.put(name, json(v)); } catch (JSONException ignored) { }
        prefs.edit().putString("mine", all.toString()).apply();
        paint();
    }

    // ---- finding the earbuds ----
    final BroadcastReceiver audioChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!visible || i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED) return;
            final int me = run;
            ui.postDelayed(new Runnable() { @Override public void run() {
                if (me == run && visible && !(gatt != null && overAudio)) { audioRetries = 0; begin(); }
            } }, 1500);
        }
    };

    void begin() {
        stopAll();
        if (Build.VERSION.SDK_INT >= 31) {
            String[] need = {"android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT"};
            if (checkSelfPermission(need[0]) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(need[1]) != PackageManager.PERMISSION_GRANTED) {
                say("Needs permission", "Allow Nearby devices so the app can reach your earbuds, then tap a mode.");
                if (!asked) { asked = true; requestPermissions(need, 1); }
                return;
            }
        }
        if (adapter == null || !adapter.isEnabled()) { say("Bluetooth is off", "Turn Bluetooth on, then tap a mode."); return; }
        bonded = null;
        for (BluetoothDevice d : adapter.getBondedDevices()) {
            String n = d.getName();
            if (n != null && n.toLowerCase(Locale.US).contains("gemini")) bonded = d;
        }
        if (bonded == null) { say("Pair your earbuds first", "Pair the Gemini II in Bluetooth settings, then tap a mode."); return; }
        final int me = run;
        boolean ok = adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            @Override public void onServiceConnected(final int profile, final BluetoothProfile proxy) {
                final boolean live = proxy.getConnectedDevices().contains(bonded);
                adapter.closeProfileProxy(profile, proxy);
                ui.post(new Runnable() { @Override public void run() {
                    if (me != run) return;
                    if (live) connect(bonded, true); else scan();
                } });
            }
            @Override public void onServiceDisconnected(int profile) { }
        }, BluetoothProfile.A2DP);
        if (!ok) scan();
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        if (visible && r.length > 1 && r[0] == 0 && r[1] == 0) begin();
    }

    void stopAll() {
        run++;
        closing = false;
        ui.removeCallbacksAndMessages(null);
        stopScan();
        if (session != null) { txOpen = session.txOpen; session = null; }
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }
        paint();
    }

    void scan() {
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { say("Bluetooth is off", "Turn Bluetooth on, then tap a mode."); return; }
        say("Looking for your earbuds", "Connect them for audio, or close and reopen the case next to your phone.");
        ScanSettings fast = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        List<ScanFilter> f = new ArrayList<ScanFilter>();
        f.add(new ScanFilter.Builder().setManufacturerData(DEVIALET, new byte[]{0}, new byte[]{0}).build());
        scanner.startScan(f, fast, scanCallback);
        final int me = run;
        ui.postDelayed(new Runnable() { @Override public void run() {
            if (me != run) return;
            stopScan();
            say("Couldn't find them", "Connect the earbuds for audio, then tap a mode.");
        } }, SCAN_MS);
    }

    void stopScan() {
        if (scanner != null && adapter.isEnabled()) {
            try { scanner.stopScan(scanCallback); } catch (RuntimeException ignored) { }
        }
        scanner = null;
    }

    final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int type, final ScanResult r) {
            ui.post(new Runnable() { @Override public void run() {
                if (scanner == null || r.getScanRecord() == null || r.getRssi() < MIN_RSSI) return;
                if (!isMine(r.getScanRecord().getManufacturerSpecificData(DEVIALET), bonded.getAddress())) return;
                stopAll();
                note("Found (" + r.getRssi() + " dBm)");
                connect(r.getDevice(), false);
            } });
        }
        @Override public void onScanFailed(final int code) {
            ui.post(new Runnable() { @Override public void run() {
                if (scanner != null) say("Scan failed (" + code + ")", "Turn Bluetooth off and on, then tap a mode.");
            } });
        }
    };

    /** The broadcast carries the last three bytes of the earbuds' real address, so only the paired set matches. */
    static boolean isMine(byte[] d, String address) {
        if (d == null || d.length < 4) return false;
        return address.toUpperCase(Locale.US).endsWith(String.format(Locale.US, "%02X:%02X:%02X", d[1], d[2], d[3]));
    }

    // ---- connection ----
    final Runnable timeout = new Runnable() { @Override public void run() { failed("no answer"); } };
    void timer(long ms) { ui.removeCallbacks(timeout); ui.postDelayed(timeout, ms); }

    void connect(BluetoothDevice d, boolean audio) {
        overAudio = audio;
        say("Connecting", audio ? "Using the audio connection." : "This takes a few seconds.");
        gatt = d.connectGatt(this, false, gattCallback, audio ? BluetoothDevice.TRANSPORT_BREDR : BluetoothDevice.TRANSPORT_LE);
        timer(CONNECT_MS);
    }

    void failed(String why) {
        boolean audio = overAudio, wasClosing = closing;
        stopAll();
        note((audio ? "Audio link: " : "Case link: ") + why);
        if (wasClosing || !visible) return;
        if (audio && audioRetries++ < 1) {
            say("Reconnecting", "");
            ui.postDelayed(new Runnable() { @Override public void run() { begin(); } }, 1500);
        } else scan();
    }

    void on(final BluetoothGatt g, final Runnable r) {
        ui.post(new Runnable() { @Override public void run() { if (g == gatt) r.run(); } });
    }

    final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, final int st, final int state) {
            on(g, new Runnable() { @Override public void run() {
                if (state == BluetoothProfile.STATE_CONNECTED && st == 0) {
                    if (!g.discoverServices()) failed("couldn't list services");
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) failed("disconnected, code " + st);
            } });
        }
        @Override public void onServicesDiscovered(final BluetoothGatt g, final int st) {
            on(g, new Runnable() { @Override public void run() {
                if (session != null) return;
                if (find(Session.MODE) == null) { failed("mode control not offered here"); return; }
                boolean eq = overAudio && find(Session.GAIN) != null && find(Session.INDEX) != null && find(Session.APPLY) != null;
                if (overAudio && !eq) note("EQ controls not offered");
                session = new Session(MainActivity.this, MainActivity.this, eq, txOpen);
                if (want >= 0) session.setMode(want); else session.readMode();   // show what they have unless you asked for a change
                if (session != null) session.loadEq();
            } });
        }
        @Override public void onCharacteristicWrite(final BluetoothGatt g, final BluetoothGattCharacteristic c, final int st) {
            on(g, new Runnable() { @Override public void run() { if (session != null) session.onWrite(c.getUuid(), st); } });
        }
        @Override public void onCharacteristicRead(final BluetoothGatt g, final BluetoothGattCharacteristic c, final int st) {
            final byte[] v = c.getValue() == null ? null : c.getValue().clone();
            on(g, new Runnable() { @Override public void run() { if (session != null) session.onRead(c.getUuid(), st, v); } });
        }
    };

    BluetoothGattCharacteristic find(UUID id) {
        BluetoothGattService s = gatt == null ? null : gatt.getService(Session.SERVICE);
        return s == null ? null : s.getCharacteristic(id);
    }

    // ---- Session callbacks ----
    @Override public boolean write(UUID id, byte[] v) {
        BluetoothGattCharacteristic c = find(id);
        if (c == null) return false;
        c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        c.setValue(v);
        return gatt.writeCharacteristic(c);
    }
    @Override public boolean read(UUID id) {
        BluetoothGattCharacteristic c = find(id);
        return c != null && gatt.readCharacteristic(c);
    }
    @Override public void started() { timer(OP_MS); }
    @Override public void broken(final String why) {
        final int me = run;
        ui.post(new Runnable() { @Override public void run() { if (me == run) failed(why); } });
    }
    @Override public void modeResult(int askedFor, int reported) {
        boolean known = reported >= 0 && reported < 3;
        if (known) mode = reported;
        if (askedFor < 0) {                   // readout on open: nothing was changed
            if (known) { status = NAMES[reported]; hint = "Reported by the earbuds"; note(NAMES[reported] + " reported"); }
            else say("Couldn't read the mode", "Tap a mode to set it.");
            return;
        }
        want = -1;
        if (reported == askedFor) {
            audioRetries = 0;
            status = NAMES[reported];
            hint = overAudio ? "Confirmed by the earbuds"
                    : "Confirmed by the earbuds. If audio doesn't start, connect them in Bluetooth settings.";
            note(NAMES[reported] + " confirmed");
        } else say("Mode didn't change", known ? "The earbuds report " + NAMES[reported] + ". Tap a mode to try again." : "Tap a mode to try again.");
    }
    @Override public void eqChanged() { eqHint = "Changes are sent when you let go of a slider"; paint(); }
    @Override public void eqProblem(String why) { eqHint = why; note(why); }
    @Override public void idle() {
        ui.removeCallbacks(timeout);
        if (session == null) return;
        txOpen = session.txOpen;
        if (closing || !overAudio) {          // finished, or case link: free the earbuds for audio
            final int me = run;
            ui.post(new Runnable() { @Override public void run() {
                if (me == run && (closing || !overAudio) && session != null && !session.busy()) stopAll();
            } });
        }
    }
}

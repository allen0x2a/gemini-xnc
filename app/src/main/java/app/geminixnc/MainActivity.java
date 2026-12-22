package app.geminixnc;

import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageInfo;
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
    String status = "Connecting", hint = "", lastBatt = "";
    String modeMsg, version = "";        // modeMsg shows in the header while a tap is unconfirmed
    final int[] batt = {-1, -1, -1, -1}; // left, right, case, case-status bits; -1 unknown
    boolean logOpen;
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
        mode = prefs.getInt("mode", -1);                 // what was shown last time; only the earbuds' answer changes it
        String[] saved = prefs.getString("batt", "").split(",");
        for (int i = 0; i < 4 && i < saved.length; i++) try { batt[i] = Integer.parseInt(saved[i]); } catch (NumberFormatException ignored) { }
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            version = pi.versionName + " (build " + pi.getLongVersionCode() + ")";
        } catch (PackageManager.NameNotFoundException ignored) { }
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

    @Override public void onBackPressed() {
        if (logOpen) { logOpen = false; web.evaluateJavascript("showLog(false)", null); }
        else super.onBackPressed();
    }

    /** What the page can ask for. Calls arrive on another thread. */
    final class Bridge {
        void go(final Runnable r) { taps.post(r); }
        @JavascriptInterface public void ready() { go(new Runnable() { @Override public void run() { pageReady = true; theme(); paint(); } }); }
        @JavascriptInterface public void mode(final int m) { go(new Runnable() { @Override public void run() { if (m >= 0 && m < 3) pick(m); } }); }
        @JavascriptInterface public void band(final int b, final double db) { go(new Runnable() { @Override public void run() {
            if (b < 0 || b > 5) return;
            if (session == null || !session.eqKnown) { note("Slider ignored: not connected yet"); return; }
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
        @JavascriptInterface public void view(final int log) { go(new Runnable() { @Override public void run() { logOpen = log == 1; } }); }
        @JavascriptInterface public void clearLog() { go(new Runnable() { @Override public void run() { lines.clear(); paint(); } }); }
        @JavascriptInterface public void copyLog() { go(new Runnable() { @Override public void run() {
            StringBuilder t = new StringBuilder();
            for (String l : lines) t.append(l).append('\n');
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Gemini xNC log", t.toString()));
        } }); }
    }

    void pick(int m) {
        want = mode = m;
        modeMsg = "Switching to " + NAMES[m];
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
            float[] last = lastEq(), shown = parse(prefs.getString("shown", ""));
            boolean cached = !ready && shown != null;
            int state = session != null && gatt != null ? 2 : gatt != null || scanner != null ? 1 : 0;
            boolean working = state == 1 || status.equals("Connecting") || status.equals("Reconnecting");
            String head = "Devialet Gemini " + (state == 2 ? "Connected" : !working ? "Not connected" : scanner != null ? "Searching" : status);
            boolean haveBatt = batt[0] >= 0 || batt[1] >= 0 || batt[2] >= 0;
            String sub = state == 2 ? (modeMsg != null ? modeMsg : battLine())
                    : working ? (haveBatt ? battLine() : hint) : join(status, hint);
            JSONObject o = new JSONObject().put("state", state).put("head", head).put("sub", sub).put("version", version).put("mode", mode)
                    .put("ready", ready).put("cached", cached).put("eq", json(ready ? session.target : cached ? shown : Eq.PRESETS[0])).put("presets", built).put("mine", mine)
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
    static String join(String a, String b) { return b == null || b.isEmpty() ? a : a + " · " + b; }
    String battLine() {
        StringBuilder t = new StringBuilder();
        boolean docked = batt[3] >= 0 && (batt[3] & 3) != 0;          // the case only reports while a bud sits in it
        for (int i = 0; i < 3; i++) {
            int v = i == 2 && !docked ? -1 : batt[i];
            t.append(i == 0 ? "" : " · ").append(Session.PART_NAMES[i]).append(' ').append(v < 0 ? "N/A" : v + "%");
        }
        return t.toString();
    }

    // ---- EQ curves ----
    void apply(float[] v) {
        if (v == null) return;
        if (session == null || !session.eqKnown) { note("Preset ignored: not connected yet"); return; }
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
        status = "Connecting"; hint = audio ? "Using the audio connection." : "This takes a few seconds.";
        note(audio ? "Connecting over the audio link" : "Connecting over the case link");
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
                if (session != null) session.watchBattery(find(Session.PARTS[0], Session.BATTERY) != null,
                        find(Session.PARTS[1], Session.BATTERY) != null, find(Session.PARTS[2], Session.BATTERY) != null);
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
        @Override public void onDescriptorWrite(final BluetoothGatt g, final BluetoothGattDescriptor d, final int st) {
            on(g, new Runnable() { @Override public void run() { if (session != null) session.onDescriptorWrite(d.getCharacteristic().getUuid(), st); } });
        }
        @Override public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c) {
            final byte[] v = c.getValue() == null ? null : c.getValue().clone();
            final UUID svc = c.getService() == null ? null : c.getService().getUuid();
            on(g, new Runnable() { @Override public void run() { if (session != null && svc != null) session.onNotify(svc, c.getUuid(), v); } });
        }
    };

    BluetoothGattCharacteristic find(UUID id) { return find(Session.SERVICE, id); }
    BluetoothGattCharacteristic find(UUID service, UUID id) {
        BluetoothGattService s = gatt == null ? null : gatt.getService(service);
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
    @Override public boolean read(UUID id) { return read(Session.SERVICE, id); }
    @Override public boolean read(UUID service, UUID id) {
        BluetoothGattCharacteristic c = find(service, id);
        return c != null && gatt.readCharacteristic(c);
    }
    @Override public boolean subscribe(UUID service, UUID id) {
        BluetoothGattCharacteristic c = find(service, id);
        if (c == null || (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) return false;
        BluetoothGattDescriptor d = c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
        if (d == null || !gatt.setCharacteristicNotification(c, true)) return false;
        d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        return gatt.writeDescriptor(d);
    }
    @Override public void battery(int part, int level) {
        batt[part] = level;
        prefs.edit().putString("batt", batt[0] + "," + batt[1] + "," + batt[2] + "," + batt[3]).apply();
        String line = battLine();
        if (!line.equals(lastBatt)) { lastBatt = line; note("Battery: " + line); } else paint();
    }
    @Override public void started() { timer(OP_MS); }
    @Override public void broken(final String why) {
        final int me = run;
        ui.post(new Runnable() { @Override public void run() { if (me == run) failed(why); } });
    }
    @Override public void modeResult(int askedFor, int reported) {
        boolean known = reported >= 0 && reported < 3;
        if (known) { mode = reported; prefs.edit().putInt("mode", reported).apply(); }
        if (askedFor < 0) {                   // readout on open: nothing was changed
            if (known) { modeMsg = null; status = NAMES[reported]; hint = "Reported by the earbuds"; note(NAMES[reported] + " reported"); }
            else { modeMsg = "Couldn't read the mode · Tap a mode to set it."; say("Couldn't read the mode", "Tap a mode to set it."); }
            return;
        }
        want = -1;
        modeMsg = null;                       // the highlighted button already shows the real mode; details go to the log
        if (reported == askedFor) {
            audioRetries = 0;
            status = NAMES[reported];
            hint = overAudio ? "Confirmed by the earbuds"
                    : "Confirmed by the earbuds. If audio doesn't start, connect them in Bluetooth settings.";
            note(NAMES[reported] + " confirmed");
        } else { status = "Mode didn't change"; hint = ""; note("Mode didn't change" + (known ? ": the earbuds report " + NAMES[reported] : "")); }
    }
    @Override public void modeChanged(int reported) {
        if (reported < 0 || reported > 2 || reported == mode) return;
        mode = reported; modeMsg = null;
        prefs.edit().putInt("mode", reported).apply();
        note(NAMES[reported] + " set on the earbuds");
    }
    @Override public void eqChanged() {
        if (session != null && session.eqKnown) prefs.edit().putString("shown", json(session.target).toString()).apply();
        paint();
    }
    @Override public void eqProblem(String why) { note(why); }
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

package com.boris.tvremote;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppQosSettings;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone as a Bluetooth keyboard + mouse + media keys for a computer (HID device profile, Android 9+).
 * Nothing is installed on the computer: it pairs with the phone like any Bluetooth keyboard.
 * Only create this class on Android 9 (API 28) or newer.
 */
@SuppressLint("MissingPermission")
public class PcHid {

    public interface Listener {
        void onPcState(int state, String hostName);
        /** The computer to reconnect to next time (null = forget). */
        void onPcHost(String address);
        /** The keyboard layout the computer is assumed to use changed (true = Russian). */
        void onPcLayout(boolean ru);
        void onPcLog(String text);
    }

    public static final int ST_UNSUPPORTED = 0, ST_BT_OFF = 1, ST_STARTING = 2, ST_READY = 3,
            ST_CONNECTING = 4, ST_CONNECTED = 5, ST_FAILED = 6;

    public static final int BTN_LEFT = 1, BTN_RIGHT = 2, BTN_MIDDLE = 4;

    static final byte ID_KEYBOARD = 1, ID_MOUSE = 2, ID_CONSUMER = 3;
    static final int LEN_KEYBOARD = 8, LEN_MOUSE = 5, LEN_CONSUMER = 2;

    /** HID report descriptor: keyboard (ID 1), mouse with wheel + horizontal pan (ID 2), media keys (ID 3). */
    static final byte[] DESCRIPTOR = bytes(
            // ---- keyboard
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02, // modifiers
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,                                                             // reserved
            0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02,                         // LEDs
            0x95, 0x01, 0x75, 0x03, 0x91, 0x01,                                                             // LED padding
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00, // 6 keys
            0xC0,
            // ---- mouse
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02, 0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02, // buttons
            0x95, 0x01, 0x75, 0x05, 0x81, 0x01,                                                             // padding
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03,
            0x81, 0x06,                                                                                     // x, y, wheel
            0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,       // AC Pan
            0xC0, 0xC0,
            // ---- media keys
            0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, 0x03,
            0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03, 0x75, 0x10, 0x95, 0x01, 0x81, 0x00,
            0xC0);

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService q = Executors.newSingleThreadExecutor();        // reports, strictly in order
    private final ExecutorService cbExec = Executors.newSingleThreadExecutor();   // Bluetooth callbacks

    private BluetoothAdapter adapter;
    private volatile BluetoothHidDevice hid;
    private volatile BluetoothDevice host;
    private volatile boolean registered, proxyRequested, stopping;
    private volatile int state = -1;
    private volatile String savedAddress;
    private volatile boolean ru;
    private int buttons;   // only touched on q

    private final Object mLock = new Object();
    private int mdx, mdy, mWheel, mPan;
    private boolean mQueued;

    public PcHid(Context ctx, Listener listener, String savedAddress, boolean ru) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.savedAddress = savedAddress;
        this.ru = ru;
    }

    public int state() { return state; }
    public boolean isConnected() { return state == ST_CONNECTED && host != null; }
    public boolean isRu() { return ru; }
    public boolean hasSavedComputer() { return savedAddress != null; }

    /** Name of the remembered computer ("" if none). */
    public String savedName() {
        BluetoothDevice d = savedDevice();
        return d == null ? "" : name(d);
    }

    private void setState(int s, String name) {
        state = s;
        main.post(() -> listener.onPcState(s, name));
    }

    private void log(String s) { main.post(() -> listener.onPcLog(s)); }

    public static String name(BluetoothDevice d) {
        if (d == null) return "";
        String n = null;
        try { n = d.getName(); } catch (Exception ignored) { }
        return n == null || n.isEmpty() ? d.getAddress() : n;
    }

    // ------------------------------------------------------------------ connection

    /** Register the phone as a Bluetooth keyboard/mouse and reconnect to the remembered computer. Safe to call often. */
    public void start() {
        stopping = false;
        if (adapter == null) {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = bm == null ? null : bm.getAdapter();
        }
        if (adapter == null) { setState(ST_UNSUPPORTED, null); log("нет Bluetooth"); return; }
        if (!adapter.isEnabled()) { setState(ST_BT_OFF, null); return; }
        if (hid != null) {
            if (!registered) register();
            else if (host == null && state != ST_CONNECTING) reconnect();
            return;
        }
        if (proxyRequested) return;
        setState(ST_STARTING, null);
        proxyRequested = adapter.getProfileProxy(ctx, serviceListener, BluetoothProfile.HID_DEVICE);
        if (!proxyRequested) {
            setState(ST_UNSUPPORTED, null);
            log("getProfileProxy(HID_DEVICE) = false");
            return;
        }
        watchStart();
    }

    private void watchStart() {
        main.postDelayed(() -> {
            if (!registered && state == ST_STARTING) {
                if (hid == null) proxyRequested = false;
                setState(hid == null ? ST_UNSUPPORTED : ST_FAILED, null);
                log(hid == null ? "HID device profile did not start" : "HID app was not registered");
            }
        }, 8000);
    }

    private void register() {
        BluetoothHidDevice h = hid;
        if (h == null) return;
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "Boris Remote", "Keyboard and mouse", "Boris", BluetoothHidDevice.SUBCLASS1_COMBO, DESCRIPTOR);
        BluetoothHidDeviceAppQosSettings qos = new BluetoothHidDeviceAppQosSettings(
                BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT, 800, 9, 0, 11250,
                BluetoothHidDeviceAppQosSettings.MAX);
        setState(ST_STARTING, null);   // before registerApp: its callback may arrive right away
        boolean ok;
        try {
            ok = h.registerApp(sdp, null, qos, cbExec, callback);
        } catch (Exception e) {
            ok = false;
            log("registerApp: " + e);
        }
        log("registerApp → " + ok);
        if (ok) watchStart();
        else if (!registered) setState(ST_FAILED, null);
    }

    private final BluetoothProfile.ServiceListener serviceListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            hid = (BluetoothHidDevice) proxy;
            register();
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            hid = null;
            host = null;
            registered = false;
            proxyRequested = false;
            if (!stopping) setState(ST_BT_OFF, null);
        }
    };

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice plugged, boolean reg) {
            registered = reg;
            log("HID " + (reg ? "registered" : "unregistered") + (plugged != null ? " (" + name(plugged) + ")" : ""));
            if (!reg) {
                host = null;
                if (!stopping) setState(ST_FAILED, null);
                return;
            }
            setState(ST_READY, null);
            BluetoothDevice target = plugged != null ? plugged : savedDevice();
            if (target != null) connect(target);
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int st) {
            if (device == null) return;
            if (st == BluetoothProfile.STATE_CONNECTED) {
                host = device;
                savedAddress = device.getAddress();
                final String a = device.getAddress();
                main.post(() -> listener.onPcHost(a));
                setState(ST_CONNECTED, name(device));
                log("connected: " + name(device));
            } else if (st == BluetoothProfile.STATE_CONNECTING) {
                if (host == null) setState(ST_CONNECTING, name(device));
            } else if (st == BluetoothProfile.STATE_DISCONNECTED) {
                if (host == null || device.equals(host)) {
                    boolean was = host != null;
                    host = null;
                    if (registered) setState(ST_READY, null);
                    if (was) log("disconnected: " + name(device));
                }
            }
        }

        @Override
        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            BluetoothHidDevice h = hid;
            if (h == null) return;
            int len = -1;
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                len = id == ID_KEYBOARD ? LEN_KEYBOARD : id == ID_MOUSE ? LEN_MOUSE : id == ID_CONSUMER ? LEN_CONSUMER : -1;
            } else if (type == BluetoothHidDevice.REPORT_TYPE_OUTPUT && id == ID_KEYBOARD) {
                len = 1;
            }
            if (len > 0) h.replyReport(device, type, id, new byte[len]);
            else h.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ);
        }

        @Override
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            BluetoothHidDevice h = hid;
            if (h != null) h.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
        }

        @Override
        public void onVirtualCableUnplug(BluetoothDevice device) {
            if (device != null && device.getAddress().equals(savedAddress)) {
                savedAddress = null;
                main.post(() -> listener.onPcHost(null));
            }
            host = null;
            if (registered) setState(ST_READY, null);
        }
    };

    private BluetoothDevice savedDevice() {
        String a = savedAddress;
        if (a == null || adapter == null || !BluetoothAdapter.checkBluetoothAddress(a)) return null;
        return adapter.getRemoteDevice(a);
    }

    private void reconnect() {
        BluetoothDevice d = savedDevice();
        if (d != null) connect(d);
    }

    /** Try again now (e.g. the computer was just switched on). */
    public void reconnectNow() {
        if (hid == null || !registered) { start(); return; }
        if (host == null && state != ST_CONNECTING) reconnect();
    }

    private volatile boolean auto;
    private volatile long autoUntil;
    private final Runnable autoTick = new Runnable() {
        @Override public void run() {
            if (!auto || stopping) return;
            if (SystemClock.uptimeMillis() > autoUntil) { auto = false; return; }   // don't keep paging (or waking) it forever
            if (adapter != null && adapter.isEnabled()) {
                if (hid == null && !proxyRequested && state != ST_UNSUPPORTED) start();
                else if (hid != null && registered && host == null && state != ST_CONNECTING) {
                    BluetoothDevice d = savedDevice();
                    if (d != null) connect(d, true);
                }
            }
            main.postDelayed(this, 8000);
        }
    };

    /**
     * While on (for 3 minutes after the last call), keep knocking on the remembered computer every few seconds:
     * it may be switched off or still starting Windows. A Bluetooth keyboard has to reconnect by itself;
     * the computer won't call it.
     */
    public void setAutoReconnect(boolean on) {
        if (on) {
            autoUntil = SystemClock.uptimeMillis() + 180_000;   // each call gives it 3 more minutes
            if (!auto) {
                auto = true;
                main.removeCallbacks(autoTick);
                main.postDelayed(autoTick, 6000);
            }
        } else {
            auto = false;
            main.removeCallbacks(autoTick);
        }
    }

    /** Connect to a computer that is already paired with the phone. */
    public void connect(BluetoothDevice d) { connect(d, false); }

    private volatile int attempt;

    private void connect(BluetoothDevice d, boolean quiet) {
        BluetoothHidDevice h = hid;
        if (h == null || !registered || d == null) return;
        setState(ST_CONNECTING, name(d));
        boolean ok;
        try { ok = h.connect(d); } catch (Exception e) { ok = false; }
        if (!quiet || !ok) log("connect " + name(d) + " → " + ok);
        if (!ok) { setState(ST_READY, null); return; }
        final int mine = ++attempt;
        main.postDelayed(() -> {
            if (mine == attempt && state == ST_CONNECTING && host == null) {
                setState(ST_READY, null);
                if (!quiet) log("no answer from " + name(d));
            }
        }, 12000);
    }

    /** Computers (and other devices) already paired with this phone, computers first. */
    public List<BluetoothDevice> bonded() {
        List<BluetoothDevice> pcs = new ArrayList<>(), rest = new ArrayList<>();
        if (adapter == null) return pcs;
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                boolean pc = d.getBluetoothClass() != null
                        && d.getBluetoothClass().getMajorDeviceClass() == android.bluetooth.BluetoothClass.Device.Major.COMPUTER;
                (pc ? pcs : rest).add(d);
            }
        } catch (Exception ignored) { }
        pcs.addAll(rest);
        return pcs;
    }

    public static boolean isComputer(BluetoothDevice d) {
        try {
            return d.getBluetoothClass() != null
                    && d.getBluetoothClass().getMajorDeviceClass() == android.bluetooth.BluetoothClass.Device.Major.COMPUTER;
        } catch (Exception e) {
            return false;
        }
    }

    public String phoneName() {
        try {
            String n = adapter == null ? null : adapter.getName();
            return n == null ? "" : n;
        } catch (Exception e) {
            return "";
        }
    }

    /** Let computers find the phone for a few minutes (for the first pairing). */
    public void makeDiscoverable(Activity a) {
        Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
        i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180);
        a.startActivity(i);
    }

    /** Stop reconnecting to the remembered computer. */
    public void forget() {
        savedAddress = null;
        BluetoothHidDevice h = hid;
        BluetoothDevice d = host;
        if (h != null && d != null) {
            try { h.disconnect(d); } catch (Exception ignored) { }
        }
    }

    public void stop() {
        stopping = true;
        main.removeCallbacksAndMessages(null);
        BluetoothHidDevice h = hid;
        if (h != null) {
            try { h.unregisterApp(); } catch (Exception ignored) { }
            try { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, h); } catch (Exception ignored) { }
        }
        hid = null;
        host = null;
        registered = false;
        proxyRequested = false;
        q.shutdownNow();
        cbExec.shutdownNow();
    }

    // ------------------------------------------------------------------ reports

    private boolean send(byte id, byte[] data) {
        BluetoothHidDevice h = hid;
        BluetoothDevice d = host;
        if (h == null || d == null) return false;
        try {
            return h.sendReport(d, id, data);
        } catch (Exception e) {
            return false;
        }
    }

    /** Run on the report queue; quietly ignored after stop(). */
    private void onQ(Runnable r) {
        try { q.execute(r); } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void sendKeys(int mods, int code) {
        send(ID_KEYBOARD, new byte[]{(byte) mods, 0, (byte) code, 0, 0, 0, 0, 0});
    }

    /** A lost "key released" report would leave the key stuck on the computer, so retry it. */
    private void releaseKeys() {
        altHeld = false;
        byte[] r = new byte[LEN_KEYBOARD];
        for (int i = 0; i < 4 && !send(ID_KEYBOARD, r); i++) pause(15);
    }

    private void sendMouse(int b, int x, int y, int w, int p) {
        send(ID_MOUSE, new byte[]{(byte) b, (byte) x, (byte) y, (byte) w, (byte) p});
    }

    private void sendConsumer(int usage) {
        send(ID_CONSUMER, new byte[]{(byte) (usage & 0xff), (byte) ((usage >> 8) & 0xff)});
    }

    private void releaseConsumer() {
        for (int i = 0; i < 4 && !send(ID_CONSUMER, new byte[LEN_CONSUMER]); i++) pause(15);
    }

    // ---- mouse

    public void move(int dx, int dy) { queueMouse(dx, dy, 0, 0); }

    /** wheel > 0 scrolls up, pan > 0 scrolls right. */
    public void scroll(int wheel, int pan) { queueMouse(0, 0, wheel, pan); }

    private void queueMouse(int dx, int dy, int w, int p) {
        synchronized (mLock) {
            mdx += dx;
            mdy += dy;
            mWheel += w;
            mPan += p;
            if (mQueued) return;
            mQueued = true;
        }
        onQ(this::flushMouse);
    }

    private static int clamp(int v) { return Math.max(-127, Math.min(127, v)); }

    private void flushMouse() {
        int x, y, w, p;
        synchronized (mLock) {
            x = mdx; y = mdy; w = mWheel; p = mPan;
            mdx = mdy = mWheel = mPan = 0;
            mQueued = false;
        }
        while (x != 0 || y != 0 || w != 0 || p != 0) {
            int sx = clamp(x), sy = clamp(y), sw = clamp(w), sp = clamp(p);
            sendMouse(buttons, sx, sy, sw, sp);
            x -= sx; y -= sy; w -= sw; p -= sp;
        }
        pause(7);
    }

    public void button(int bit, boolean down) {
        onQ(() -> {
            buttons = down ? (buttons | bit) : (buttons & ~bit);
            sendMouse(buttons, 0, 0, 0, 0);
        });
    }

    public void click(int bit) {
        onQ(() -> {
            sendMouse(buttons | bit, 0, 0, 0, 0);
            pause(20);
            sendMouse(buttons, 0, 0, 0, 0);
        });
    }

    // ---- keyboard

    public void keyDown(int mods, int code) { onQ(() -> sendKeys(mods, code)); }

    public void keyUp() { onQ(this::releaseKeys); }

    public void tap(int mods, int code) { onQ(() -> tapNow(mods, code)); }

    private void tapNow(int mods, int code) {
        sendKeys(mods, code);
        pause(14);
        releaseKeys();
        pause(10);
    }

    public void backspaces(int n) {
        onQ(() -> { for (int i = 0; i < n; i++) tapNow(0, HidKeys.BACKSPACE); });
    }

    private boolean altHeld;   // only touched on q
    private final Runnable altRelease = () -> onQ(() -> {
        if (altHeld) { releaseKeys(); altHeld = false; }
    });

    /** Alt+Tab like on a keyboard: Alt stays held for a moment, so repeated taps walk through the windows. */
    public void altTab() {
        main.removeCallbacks(altRelease);
        onQ(() -> {
            if (!altHeld) { sendKeys(HidKeys.MOD_ALT, 0); altHeld = true; pause(30); }
            sendKeys(HidKeys.MOD_ALT, HidKeys.TAB);
            pause(20);
            sendKeys(HidKeys.MOD_ALT, 0);
        });
        main.postDelayed(altRelease, 1300);
    }

    /** Type text; switches the computer between English and Russian (Win+Space) when a letter needs it. */
    public void typeText(String s) { onQ(() -> typeNow(s)); }

    private void typeNow(String s) {
        boolean[] st = {ru};
        for (int[] k : HidKeys.plan(s, st)) {
            if (k == HidKeys.SWITCH_LAYOUT) switchLayoutNow();
            else tapNow(k[0], k[1]);
        }
    }

    /**
     * The computer was not in the layout we assumed, so the text came out wrong ("ghbdtn" instead of "привет").
     * Erase it, flip our assumption (now it matches the computer) and type it again; the Win+Space sent
     * this time switches the right way. Also re-syncs everything typed afterwards.
     */
    public void fixLayout(String typed) {
        onQ(() -> {
            int n = 0;
            for (int i = 0; i < typed.length(); i++) if (HidKeys.typeable(typed.charAt(i))) n++;
            for (int i = 0; i < n; i++) tapNow(0, HidKeys.BACKSPACE);
            ru = !ru;
            final boolean r = ru;
            main.post(() -> listener.onPcLayout(r));
            typeNow(typed);
        });
    }

    /** Switch the computer's keyboard layout (Win+Space) and remember the new one. */
    public void switchLayout() { onQ(this::switchLayoutNow); }

    private void switchLayoutNow() {
        tapNow(HidKeys.MOD_WIN, HidKeys.SPACE);
        ru = !ru;
        final boolean r = ru;
        main.post(() -> listener.onPcLayout(r));
        pause(350);   // Windows needs a moment before the new layout applies
    }

    /** Fix the remembered layout without pressing anything on the computer. */
    public void setRu(boolean r) {
        ru = r;
        main.post(() -> listener.onPcLayout(r));
    }

    // ---- media keys

    public void consumerDown(int usage) { onQ(() -> sendConsumer(usage)); }

    public void consumerTap(int usage) {
        onQ(() -> {
            sendConsumer(usage);
            pause(25);
            releaseConsumer();
        });
    }

    public void consumerUp() { onQ(this::releaseConsumer); }
}

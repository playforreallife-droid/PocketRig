package app.pocketrig;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.TextView;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Calendar;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.net.HttpURLConnection;
import java.net.URL;

/** Home screen that shows the laptop's sensors and FPS, fetched from the PC agent over adb reverse. */
public class MainActivity extends Activity {
    static final int PORT = 28260, BEACON_PORT = 28261;
    static final String USB_HOST = "127.0.0.1";   // reached through adb reverse when the cable is in
    static final long POLL_MS = 500;
    static final int ALERTS = 3;                       // Windows errors and live warnings; opened by a swipe down
    static final int SCREEN = 4;                       // the laptop's screen, live
    private int screenFrom;                            // page to go back to from the screen
    private ScreenView screen;
    private FrameLayout screenPage;                    // video surface + the screen view on top

    private DashView dash;
    private ButtonsView buttons;
    private TouchpadView pad;
    private EditText typer;                         // hidden field that receives the phone keyboard
    private String typed = "";
    private boolean typerReset;
    private InputLink input;
    private View[] pages;
    private RetroOverlay retro;
    private AlertsView alerts;
    private Thread eventsPoller;
    private volatile JSONObject myLast;
    private volatile org.json.JSONArray myEvents;
    private volatile int page;
    private final ExecutorService sendExec = Executors.newSingleThreadExecutor();
    private volatile String token;                 // shared secret for Fn commands, fetched over USB
    private volatile String activeHost;            // host of the last successful poll
    private float brightness = -2f;
    private final ExecutorService weatherExec = Executors.newSingleThreadExecutor();
    private long weatherAt, weatherTryAt;
    static final String DEFAULT_CITY = "";            // no city until the user sets one: no weather, no network calls
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private Thread poller, listener;
    private volatile String wifiHost;              // PC address learned from its UDP broadcast
    private volatile String pairedName;            // host name of the PC this phone is paired with
    private volatile boolean needPairing;
    private volatile boolean pairAsked;            // the pairing dialog pops up by itself only once per start          // the PC answered 403: token missing or from another PC
    private final java.util.Map<String, String> seenPcs = new java.util.concurrent.ConcurrentHashMap<>();   // name -> ip
    private volatile boolean lastWasUsb = true;
    private long lastUsbTry;
    private WifiManager.MulticastLock mlock;
    private SharedPreferences prefs;
    private boolean keepOn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("pcmonitor", MODE_PRIVATE);
        wifiHost = prefs.getString("wifiHost", null);
        pairedName = prefs.getString("pairedName", null);
        token = prefs.getString("token", null);
        dash = new DashView(this);
        dash.setTiles(prefs.getString("tiles", DashView.DEFAULT_TILES));
        dash.setOnTilesChanged(this::saveTiles);
        dash.setOnTimerTap(this::showTimerMenu);
        dash.setOnLongClickListener(v -> {
            int slot = dash.touchedSlot();
            if (slot >= 0) showTileMenu(slot); else showMenu();
            return true;
        });
        dash.setOnFn(() -> showFn(true));
        buttons = new ButtonsView(this);
        buttons.setSender(this::sendAction);
        buttons.setOnBack(() -> showFn(false));
        buttons.setOnPad(() -> showPage(2));
        buttons.setOnTimer(this::showTimerMenu);
        buttons.setVisibility(View.GONE);
        input = new InputLink(new InputLink.HostSource() {
            @Override public String host() { return activeHost; }
            @Override public String token() { return token; }
        });
        pad = new TouchpadView(this);
        pad.setLink(input);
        pad.setListener(new TouchpadView.Listener() {
            @Override public void onBack() { showPage(1); }
            @Override public void onKeyboard() { toggleKeyboard(); }
            @Override public void onScreen() { showPage(SCREEN); }
        });
        screen = new ScreenView(this);
        screen.setSource(new InputLink.HostSource() {
            @Override public String host() { return activeHost; }
            @Override public String token() { return token; }
        });
        screen.setLink(input);
        screen.setListener(new ScreenView.Listener() {
            @Override public void onBack() { showPage(screenFrom); }
            @Override public void onKeyboard() { toggleKeyboard(); }
        });
        screenPage = new FrameLayout(this);
        screenPage.setBackgroundColor(android.graphics.Color.BLACK);
        android.view.TextureView tv = new android.view.TextureView(this);
        screenPage.addView(tv);
        screenPage.addView(screen);
        screen.setVideoView(tv);
        screenPage.setVisibility(View.GONE);
        pad.setVisibility(View.GONE);
        alerts = new AlertsView(this);
        alerts.setOnBack(() -> showPage(0));
        alerts.setOnLongClickListener(v -> { showMenu(); return true; });
        alerts.setVisibility(View.GONE);
        try {                                       // last known error lists, so they show before the first fetch
            String mj = prefs.getString("myEventsJson", null);
            if (mj != null) { myEvents = new org.json.JSONArray(mj); alerts.setMyEvents(myEvents); }
        } catch (Exception ignored) { }
        dash.setOnAlerts(() -> showPage(ALERTS));
        typer = makeTyper();
        FrameLayout root = new FrameLayout(this);
        root.addView(typer, new FrameLayout.LayoutParams(1, 1));
        root.addView(dash);
        root.addView(buttons);
        root.addView(pad);
        root.addView(alerts);
        root.addView(screenPage);
        pages = new View[]{dash, buttons, pad, alerts, screenPage};
        retro = new RetroOverlay(this, root);
        root.addView(retro);
        retro.set(prefs.getBoolean("retro", false), false);
        dash.setOnKonami(() -> {
            boolean on = !retro.isOn();
            prefs.edit().putBoolean("retro", on).apply();
            retro.set(on, true);
            Toast.makeText(this, on ? L.t("Ретро-режим включён", "Retro mode on") : L.t("Ретро-режим выключен", "Retro mode off"), Toast.LENGTH_SHORT).show();
        });
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(lp);
        setContentView(root);
        try {
            String wj = prefs.getString("weather", null);
            if (wj != null) dash.setWeather(new JSONObject(wj), null);
        } catch (Exception ignored) { }
        applyOrientation();
        setKeepOn(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideBars();
        if (page == 2 || page == SCREEN) input.start();
        if (page == SCREEN) screen.start();
        running = true;
        poller = new Thread(this::pollLoop, "poller");
        poller.start();
        eventsPoller = new Thread(this::eventsLoop, "events");
        eventsPoller.start();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            mlock = wm.createMulticastLock("pcmonitor");
            mlock.setReferenceCounted(false);
            mlock.acquire();
        }
        listener = new Thread(this::listenLoop, "beacon");
        listener.start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        running = false;
        if (input != null) input.stop();
        if (screen != null) screen.stop();
        if (poller != null) poller.interrupt();
        if (eventsPoller != null) eventsPoller.interrupt();
        if (listener != null) listener.interrupt();
        DatagramSocket ds = beaconSocket;
        if (ds != null) ds.close();
        if (mlock != null && mlock.isHeld()) mlock.release();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    @Override
    public void onBackPressed() {
        if (page == ALERTS) showPage(0);
        else if (page == SCREEN) showPage(screenFrom);
        else if (page > 0) showPage(page - 1);           // otherwise: home screen, nowhere to go back to
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        showPage(0);                                // Home pressed: back to the dashboard
    }

    private void showFn(boolean show) { showPage(show ? 1 : 0); }

    private void showPage(int to) {
        if (to == page) return;
        if (to == SCREEN) screenFrom = page == ALERTS ? 0 : page;
        View in = pages[to], out = pages[page];
        boolean fwd = order(to) > order(page);
        page = to;
        float w = getWindow().getDecorView().getWidth(), hgt = getWindow().getDecorView().getHeight();
        in.setVisibility(View.VISIBLE);
        if (to == ALERTS || pages[ALERTS] == out) {        // the alerts page (above the others) slides down / back up
            boolean down = to == ALERTS;
            View moving = down ? in : out;
            if (down) moving.setTranslationY(-hgt);
            moving.animate().translationY(down ? 0 : -hgt).setDuration(240).withEndAction(() -> {
                if (pages[page] != out) out.setVisibility(View.GONE);
                out.setTranslationY(0);
            }).start();
        } else {
            in.setTranslationX(fwd ? w : -w);
            in.animate().translationX(0).setDuration(220).start();
            out.animate().translationX(fwd ? -w : w).setDuration(220).withEndAction(() -> {
                if (pages[page] != out) out.setVisibility(View.GONE);
                out.setTranslationX(0);
            }).start();
        }
        if (to == 2 || to == SCREEN) input.start();
        else { input.stop(); hideKeyboard(); }
        if (to == SCREEN) screen.start(); else screen.stop();
        if (to == ALERTS) {
            prefs.edit().putLong("alertsSeen", System.currentTimeMillis()).apply();
            dash.setAlertBadge(0);
            if (eventsPoller != null) eventsPoller.interrupt();
        }
    }

    private static int order(int pg) { return pg == SCREEN ? 3 : pg; }

    // ---------- phone keyboard -> laptop ----------
    private EditText makeTyper() {
        EditText t = new EditText(this) {
            @Override public boolean onKeyPreIme(int code, KeyEvent ev) {
                if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                    keyboardShown = false;                 // the user closed the keyboard with Back
                    pad.setKeyboardShown(false);
                    ui.postDelayed(MainActivity.this::hideBars, 300);
                }
                return super.onKeyPreIme(code, ev);
            }
        };
        t.setAlpha(0f);
        t.setBackground(null);
        t.setCursorVisible(false);
        t.setSingleLine(true);
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        t.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        t.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable e) {
                if (typerReset) return;
                String now = e.toString();
                int common = 0, max = Math.min(now.length(), typed.length());
                while (common < max && now.charAt(common) == typed.charAt(common)) common++;
                for (int i = common; i < typed.length(); i++) input.key("back");   // keyboard corrected a word
                if (now.length() > common) input.text(now.substring(common));
                typed = now;
                if (now.length() > 60 && now.endsWith(" ")) resetTyper();          // keep the field short
            }
        });
        t.setOnEditorActionListener((v, id, ev) -> { input.key("enter"); resetTyper(); return true; });
        t.setOnKeyListener((v, code, ev) -> {
            if (ev.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (code == KeyEvent.KEYCODE_DEL && typed.isEmpty()) { input.key("back"); return true; }
            if (code == KeyEvent.KEYCODE_ENTER) { input.key("enter"); resetTyper(); return true; }
            return false;
        });
        return t;
    }

    private void resetTyper() {
        typerReset = true;
        typer.setText("");
        typed = "";
        typerReset = false;
    }

    private boolean keyboardShown;

    private void toggleKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        // always open: the keyboard can be closed by its own arrow, which we never hear about,
        // so "is it shown" may be stale and a toggle would do nothing
        resetTyper();
        typer.requestFocus();
        imm.showSoftInput(typer, InputMethodManager.SHOW_IMPLICIT);
        keyboardShown = true;
        pad.setKeyboardShown(true);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(typer.getWindowToken(), 0);
        typer.clearFocus();
        keyboardShown = false;
        if (pad != null) pad.setKeyboardShown(false);
        hideBars();
    }

    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private void setKeepOn(boolean on) {
        if (on == keepOn) return;
        keepOn = on;
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void pollLoop() {
        while (running) {
            JSONObject data = null;
            String error = null, link = null;
            // USB first (cheap to try: refused at once without the cable), then Wi-Fi.
            long now = System.currentTimeMillis();
            boolean tryUsb = lastWasUsb || wifiHost == null || now - lastUsbTry > 5000;
            if (tryUsb) {
                lastUsbTry = now;
                try { data = fetch(USB_HOST, 600); link = "USB"; } catch (Exception e) { error = e.getClass().getSimpleName(); }
            }
            String host = wifiHost;
            if (data == null && host != null) {
                try { data = fetch(host, 1500); link = "Wi-Fi"; } catch (Exception e) { error = e.getClass().getSimpleName(); }
            }
            if (data != null) {
                lastWasUsb = "USB".equals(link);
                activeHost = lastWasUsb ? USB_HOST : host;
                needPairing = false;
                if (lastWasUsb && token == null) fetchToken();
                String hn = data.optString("host", "");
                if (lastWasUsb && !hn.isEmpty() && !hn.equals(pairedName)) {   // the cable pairs too
                    pairedName = hn;
                    prefs.edit().putString("pairedName", hn).apply();
                }
            }
            if (data == null && needPairing) error = "pair";
            // first start, or the PC was reinstalled: offer pairing once a PC shows up on the Wi-Fi
            if (data == null && !pairAsked && (token == null || needPairing) && !seenPcs.isEmpty()) {
                pairAsked = true;
                ui.post(this::askPair);
            }
            final JSONObject d = data;
            final String err = error, lk = link;
            ui.post(() -> {
                myLast = d;
                alerts.setMine(d, d != null);
                if (d != null) {
                    dash.update(d, lk);
                    dash.setTimer(d.optJSONObject("timer"));
                    buttons.setTimer(d.optJSONObject("timer"));
                }
                else dash.disconnected(err);
                buttons.update(d == null ? null : d.optJSONObject("pc"), !dash.clockMode(), token != null);
                if (page == 2) pad.invalidate();
                maybeFetchWeather();
                applyPower();
            });
            try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { return; }
        }
    }

    /** Night clock when the laptop is away; dimmer at night; screen kept on only when it makes sense. */
    private void applyPower() {
        Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        boolean charging = bat != null && bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        int level = bat == null ? -1 : bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / Math.max(1, bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        float temp = bat == null ? Float.NaN : bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE) / 10f;
        if (temp < -40 || temp > 120) temp = Float.NaN;
        dash.setPhoneBattery(level, charging, temp);
        boolean clock = dash.clockMode() && page != ALERTS && page != SCREEN;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        boolean night = hour >= 23 || hour < 7;
        float want = clock ? (night ? 0.01f : 0.10f) : (night ? 0.12f : -1f);   // -1 = system brightness
        if (want != brightness) {
            brightness = want;
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = want;
            getWindow().setAttributes(lp);
        }
        if (clock && page != 0) showPage(0);
        setKeepOn(!clock || charging);   // night clock stays on only while charging
    }

    private void fetchToken() {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://" + USB_HOST + ":" + PORT + "/token").openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(1500);
            try (InputStream in = c.getInputStream()) {
                String t = new JSONObject(readAll(in)).optString("token", null);
                if (t != null && t.length() >= 32) {
                    token = t;
                    prefs.edit().putString("token", t).apply();
                }
            } finally {
                c.disconnect();
            }
        } catch (Exception ignored) { }
    }

    // ---------- pairing over Wi-Fi with the 6-digit code from the PC ----------
    private void askPair() {
        final String[] names = seenPcs.keySet().toArray(new String[0]);
        java.util.Arrays.sort(names);
        String[] items = new String[names.length + 1];
        for (int i = 0; i < names.length; i++) items[i] = names[i] + "  (" + seenPcs.get(names[i]) + ")";
        items[names.length] = L.t("Ввести адрес вручную…", "Enter the address manually…");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(names.length == 0 ? L.t("ПК в сети не найден", "No PC found on this Wi-Fi") : L.t("Выбери ПК", "Pick your PC"))
                .setItems(items, (d, w) -> {
                    if (w < names.length) askCode(names[w], seenPcs.get(names[w]));
                    else askAddress();
                })
                .setOnCancelListener(d -> hideBars())
                .show();
    }

    private void askAddress() {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("192.168.1.10");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Адрес ПК", "PC address"))
                .setView(et)
                .setPositiveButton("OK", (d, w) -> { String a = et.getText().toString().trim(); if (!a.isEmpty()) askCode(null, a); else hideBars(); })
                .setNegativeButton(L.t("Отмена", "Cancel"), (d, w) -> hideBars())
                .show();
    }

    private void askCode(String name, String ip) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("123 456");
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Код с экрана ПК", "Code shown on the PC"))
                .setMessage(L.t("На ПК: Пуск → PocketRig → «Подключить телефон».", "On the PC: Start → PocketRig → \"Pair a phone\"."))
                .setView(et)
                .setPositiveButton("OK", (d, w) -> {
                    String code = et.getText().toString().replaceAll("\\D", "");
                    sendExec.execute(() -> pair(name, ip, code));
                    hideBars();
                })
                .setNegativeButton(L.t("Отмена", "Cancel"), (d, w) -> hideBars())
                .show();
    }

    private void pair(String name, String ip, String code) {
        String msg;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + ":" + PORT + "/pair").openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.getOutputStream().write(new JSONObject().put("code", code).toString().getBytes("UTF-8"));
            if (c.getResponseCode() == 200) {
                JSONObject r;
                try (InputStream in = c.getInputStream()) { r = new JSONObject(readAll(in)); }
                token = r.getString("token");
                pairedName = r.optString("host", name);
                wifiHost = ip;
                needPairing = false;
                prefs.edit().putString("token", token).putString("pairedName", pairedName).putString("wifiHost", ip).apply();
                msg = L.t("Подключено: ", "Paired with ") + pairedName;
            } else msg = L.t("Неверный или устаревший код", "Wrong or expired code");
            c.disconnect();
        } catch (Exception e) {
            msg = L.t("ПК не отвечает: ", "The PC does not answer: ") + e.getClass().getSimpleName();
        }
        final String m = msg;
        ui.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
    }

    private void sendAction(String action) {
        try { postAction(new JSONObject().put("a", action)); } catch (Exception ignored) { }
    }

    private void showTimerMenu() {
        final String[] items = {L.t("Сон через 15 мин", "Sleep in 15 min"), L.t("Сон через 30 мин", "Sleep in 30 min"), L.t("Сон через 45 мин", "Sleep in 45 min"), L.t("Сон через 60 мин", "Sleep in 60 min"), L.t("Сон через 90 мин", "Sleep in 90 min"),
                L.t("Выключить через 30 мин", "Shut down in 30 min"), L.t("Выключить через 60 мин", "Shut down in 60 min"), L.t("Выключить через 2 часа", "Shut down in 2 hours"), L.t("Отменить таймер", "Cancel the timer")};
        final int[] mins = {15, 30, 45, 60, 90, 30, 60, 120, 0};
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Таймер ПК", "PC timer"))
                .setItems(items, (dlg, which) -> {
                    try {
                        if (mins[which] == 0) postAction(new JSONObject().put("a", "timer_cancel"));
                        else postAction(new JSONObject().put("a", "timer").put("do", which >= 5 ? "shutdown" : "sleep").put("min", mins[which]));
                    } catch (Exception ignored) { }
                    hideBars();
                })
                .setOnCancelListener(d -> hideBars())
                .show();
    }

    private void postAction(JSONObject body) {
        final String host = activeHost, tk = token;
        if (host == null || tk == null) {
            Toast.makeText(this, tk == null ? L.t("Сначала подключи телефон: меню → «Подключить ПК по коду»", "Pair the phone first: menu → \"Pair a PC with a code\"") : L.t("ПК не в сети", "PC offline"),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        sendExec.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + PORT + "/action").openConnection();
                c.setConnectTimeout(1500);
                c.setReadTimeout(3000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("X-Token", tk);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.toString().getBytes("UTF-8"));
                }
                int code = c.getResponseCode();
                if (code == 403) {                         // the laptop's key changed: fetch it again over USB
                    token = null;
                    prefs.edit().remove("token").apply();
                } else if (code == 200) {
                    try (InputStream in = c.getInputStream()) {
                        JSONObject r = new JSONObject(readAll(in));
                        ui.post(() -> {
                            if (r.has("pc")) buttons.update(r.optJSONObject("pc"), true, true);
                            if (r.has("timer")) { buttons.setTimer(r.optJSONObject("timer")); dash.setTimer(r.optJSONObject("timer")); }
                        });
                    }
                }
                c.disconnect();
            } catch (Exception ignored) { }
        });
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }

    private volatile DatagramSocket beaconSocket;

    /** Listens for the laptop's "PCMON1 <port> <name>" broadcast and remembers its address. */
    private void listenLoop() {
        while (running) {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(new InetSocketAddress(BEACON_PORT));
                beaconSocket = ds;
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket pk = new DatagramPacket(buf, buf.length);
                    ds.receive(pk);
                    String msg = new String(pk.getData(), 0, pk.getLength(), "UTF-8");
                    if (!msg.startsWith("PCMON1 ")) continue;
                    String ip = pk.getAddress().getHostAddress();
                    String[] parts = msg.trim().split(" ", 3);
                    String name = parts.length > 2 ? parts[2] : ip;
                    seenPcs.put(name, ip);
                    if (pairedName != null && !pairedName.equalsIgnoreCase(name)) continue;   // someone else's PC
                    if (!ip.equals(wifiHost)) {
                        wifiHost = ip;
                        prefs.edit().putString("wifiHost", ip).apply();
                    }
                }
            } catch (Exception e) {
                if (!running) return;
                try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
            } finally {
                beaconSocket = null;
            }
        }
    }

    private JSONObject fetch(String host, int timeout) throws Exception { return fetch(host, PORT, timeout, 1500); }

    private JSONObject fetch(String host, int port, int timeout, int readTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/stats").openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(readTimeout);
        c.setUseCaches(false);
        String tk = token;
        if (tk != null) c.setRequestProperty("X-Token", tk);
        if (c.getResponseCode() == 403) { needPairing = true; throw new java.io.IOException("not paired"); }
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(out.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
    }

    private String getText(String host, int port, String path, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + path).openConnection();
        c.setConnectTimeout(Math.min(timeout, 2500));
        c.setReadTimeout(timeout);
        c.setUseCaches(false);
        String tk = token;
        if (tk != null) c.setRequestProperty("X-Token", tk);
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    /** Every minute (or when the alerts page opens): the Windows error list and the red badge. */
    private void eventsLoop() {
        while (running) {
            String mh = activeHost;
            if (mh != null) {
                try {
                    String body = getText(mh, PORT, "/events", 5000);
                    myEvents = new org.json.JSONArray(body);
                    prefs.edit().putString("myEventsJson", body).apply();
                } catch (Exception ignored) { }
            }
            final org.json.JSONArray me = myEvents;
            long seen = prefs.getLong("alertsSeen", 0);
            final int badge = AlertsView.serious(me, myLast, seen);
            ui.post(() -> {
                alerts.setMyEvents(me);
                dash.setAlertBadge(page == ALERTS ? 0 : badge);
            });
            try { Thread.sleep(page == ALERTS ? 15_000 : 60_000); } catch (InterruptedException e) { if (!running) return; }
        }
    }

    // ---------- menu ----------
    private void saveTiles() { prefs.edit().putString("tiles", dash.tiles()).apply(); }

    /** Long press on a tile: choose what it shows. The app menu is the last item. */
    private void showTileMenu(int slot) {
        java.util.List<String> kinds = new java.util.ArrayList<>(), items = new java.util.ArrayList<>();
        for (int i = 0; i < DashView.KINDS.length; i++) {
            String kind = DashView.KINDS[i];
            if (!dash.available(kind)) continue;
            kinds.add(kind);
            items.add((kind.equals(dash.tileAt(slot)) ? "✓  " : "") + DashView.KIND_NAMES[i]);
        }
        items.add(L.t("Вернуть все плитки как было", "Reset all tiles"));
        items.add(L.t("Меню приложения…", "App menu…"));
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Что показывать в этой плитке", "What this tile shows"))
                .setItems(items.toArray(new String[0]), (dlg, which) -> {
                    hideBars();
                    if (which < kinds.size()) dash.setTile(slot, kinds.get(which));
                    else if (which == kinds.size()) { dash.setTiles(DashView.DEFAULT_TILES); saveTiles(); }
                    else showMenu();
                })
                .setOnCancelListener(d -> hideBars())
                .show();
    }

    private void showMenu() {
        boolean land = prefs.getBoolean("landscape", true);
        String[] items = {
                land ? L.t("Повернуть: вертикально", "Rotate: portrait") : L.t("Повернуть: горизонтально", "Rotate: landscape"),
                L.t("Сменить рабочий стол телефона", "Change the phone's home app"),
                L.t("Настройки Android", "Android settings"),
                L.t("Город для погоды: ", "Weather city: ") + prefs.getString("city", DEFAULT_CITY),
                L.t("Показать ночной экран", "Show the night clock"),
                L.t("Ошибки и предупреждения", "Errors and warnings"),
                L.t("Экран ПК", "PC screen"),
                L.t("Подключить ПК по коду", "Pair a PC with a code"),
                L.t("Сообщить об ошибке", "Report a bug"),
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("PocketRig")
                .setItems(items, (dlg, which) -> {
                    switch (which) {
                        case 0:
                            prefs.edit().putBoolean("landscape", !land).apply();
                            applyOrientation();
                            break;
                        case 1: start(new Intent(Settings.ACTION_HOME_SETTINGS)); break;
                        case 2: start(new Intent(Settings.ACTION_SETTINGS)); break;
                        case 3: askCity(); break;
                        case 4: dash.preview(60_000); applyPower(); break;
                        case 5: showPage(ALERTS); break;
                        case 6: showPage(SCREEN); break;
                        case 7: askPair(); break;
                        case 8: reportBug(); break;
                    }
                })
                .show();
    }

    // ---------- bug report ----------
    /** GitHub repository that receives bug reports ("owner/name"). */
    static final String REPO = "playforreallife-droid/PocketRig";

    /** Collects phone + agent diagnostics, shows them, then opens a prefilled GitHub issue or copies the text. */
    private void reportBug() {
        Toast.makeText(this, L.t("Собираю диагностику…", "Collecting diagnostics…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            StringBuilder b = new StringBuilder();
            String ver = "?";
            try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
            b.append("PocketRig app ").append(ver).append('\n')
             .append("Phone: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
             .append(", Android ").append(android.os.Build.VERSION.RELEASE)
             .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
             .append("Language: ").append(java.util.Locale.getDefault()).append('\n');
            String host = activeHost;
            b.append("Link: ").append(host == null ? "none" : "127.0.0.1".equals(host) ? "USB" : "Wi-Fi")
             .append(", paired: ").append(token != null).append(", PC seen on Wi-Fi: ").append(wifiHost != null)
             .append(", needs pairing: ").append(needPairing).append("\n\n");
            if (host != null) {
                try { b.append(getText(host, PORT, "/diag", 6000)); }
                catch (Exception e) { b.append("Agent diagnostics unavailable: ").append(e.getClass().getSimpleName()); }
            } else {
                b.append("Agent not reachable.");
            }
            String text = b.toString().replaceAll("\\b(?!127\\.)\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b", "x.x.x.x");
            ui.post(() -> showReport(text));
        }, "report").start();
    }

    private void showReport(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad / 2, pad, pad / 2);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Проверь, что уйдёт в отчёт", "Check what goes into the report"))
                .setView(sv)
                .setPositiveButton(L.t("Открыть GitHub", "Open GitHub"), (d, w) -> {
                    String diag = text.length() > 5000 ? text.substring(text.length() - 5000) : text;
                    try {
                        String url = "https://github.com/" + REPO + "/issues/new?template=bug_report.yml&diag="
                                + java.net.URLEncoder.encode(diag, "UTF-8");
                        Intent view = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            startActivity(view);
                        } catch (android.content.ActivityNotFoundException noBrowser) {
                            // no web browser on this phone: copy the text and show where to paste it
                            copyReport(text);
                            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle(L.t("На телефоне нет браузера", "No web browser on this phone"))
                                    .setMessage(L.t("Диагностика скопирована. Открой на ПК или другом устройстве:\n\n",
                                                    "The diagnostics are copied. Open this on a PC or another device:\n\n")
                                            + "github.com/" + REPO + "/issues/new")
                                    .setPositiveButton("OK", null)
                                    .show();
                        }
                    } catch (Exception e) {
                        Toast.makeText(this, L.t("Не удалось открыть", "Could not open"), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton(L.t("Копировать", "Copy"), (d, w) -> {
                    copyReport(text);
                    Toast.makeText(this, L.t("Скопировано", "Copied"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(L.t("Закрыть", "Close"), null)
                .show();
    }

    private void copyReport(String text) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("PocketRig diagnostics", text));
    }

    // ---------- weather (Open-Meteo, no key) ----------
    private void maybeFetchWeather() {
        long now = System.currentTimeMillis();
        if (now - weatherAt < 15 * 60_000 || now - weatherTryAt < 60_000) return;
        weatherTryAt = now;
        weatherExec.execute(this::fetchWeather);
    }

    private void fetchWeather() {
        try {
            String city = prefs.getString("city", DEFAULT_CITY);
            if (city.trim().isEmpty()) { weatherAt = System.currentTimeMillis(); return; }
            double lat, lon;
            if (prefs.contains("lat") && city.equals(prefs.getString("geoCity", ""))) {
                lat = Double.longBitsToDouble(prefs.getLong("lat", 0));
                lon = Double.longBitsToDouble(prefs.getLong("lon", 0));
            } else {
                JSONObject g = getJson("https://geocoding-api.open-meteo.com/v1/search?count=1&language=" + (L.RU ? "ru" : "en") + "&name="
                        + java.net.URLEncoder.encode(city, "UTF-8"));
                org.json.JSONArray res = g.optJSONArray("results");
                if (res == null || res.length() == 0) {
                    ui.post(() -> dash.setWeather(null, L.t("Город «", "City \"") + city + L.t("» не найден", "\" not found")));
                    weatherAt = System.currentTimeMillis();
                    return;
                }
                JSONObject r0 = res.getJSONObject(0);
                lat = r0.getDouble("latitude");
                lon = r0.getDouble("longitude");
                prefs.edit().putLong("lat", Double.doubleToLongBits(lat)).putLong("lon", Double.doubleToLongBits(lon))
                        .putString("geoCity", city).putString("cityName", r0.optString("name", city)).apply();
            }
            JSONObject f = getJson(String.format(java.util.Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&timezone=auto&forecast_days=2"
                            + "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m,is_day"
                            + "&daily=temperature_2m_max,temperature_2m_min,weather_code", lat, lon));
            JSONObject cur = f.getJSONObject("current"), daily = f.getJSONObject("daily");
            JSONObject wx = new JSONObject()
                    .put("city", prefs.getString("cityName", city))
                    .put("temp", cur.getDouble("temperature_2m"))
                    .put("feels", cur.getDouble("apparent_temperature"))
                    .put("code", cur.getInt("weather_code"))
                    .put("wind", cur.getDouble("wind_speed_10m"))
                    .put("day", cur.getInt("is_day") == 1)
                    .put("tmin", daily.getJSONArray("temperature_2m_min").getDouble(0))
                    .put("tmax", daily.getJSONArray("temperature_2m_max").getDouble(0))
                    .put("t2min", daily.getJSONArray("temperature_2m_min").getDouble(1))
                    .put("t2max", daily.getJSONArray("temperature_2m_max").getDouble(1))
                    .put("t2code", daily.getJSONArray("weather_code").getInt(1))
                    .put("at", System.currentTimeMillis());
            prefs.edit().putString("weather", wx.toString()).apply();
            weatherAt = System.currentTimeMillis();
            ui.post(() -> dash.setWeather(wx, null));
        } catch (Exception e) {
            // keep the last forecast; try again in a minute
        }
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            return new JSONObject(readAll(in));
        } finally {
            c.disconnect();
        }
    }

    private void askCity() {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(prefs.getString("city", DEFAULT_CITY));
        et.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(L.t("Город для погоды", "Weather city"))
                .setView(et)
                .setPositiveButton("OK", (d, w) -> {
                    String c = et.getText().toString().trim();
                    if (c.isEmpty()) return;
                    prefs.edit().putString("city", c).apply();
                    weatherAt = 0; weatherTryAt = 0;
                    maybeFetchWeather();
                    hideBars();
                })
                .setNegativeButton(L.t("Отмена", "Cancel"), (d, w) -> hideBars())
                .show();
    }

    private void applyOrientation() {
        setRequestedOrientation(prefs.getBoolean("landscape", true)
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }


    private void start(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, L.t("Не удалось открыть", "Could not open"), Toast.LENGTH_SHORT).show();
        }
    }
}

package app.pocketrig;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

/** Fn page: a grid of buttons that send commands to the laptop. */
public class ButtonsView extends View {
    interface Sender { void send(String action); }

    private static final int BG_TOP = Color.rgb(13, 17, 26), BG_BOTTOM = Color.rgb(5, 7, 11);
    private static final int TILE_TOP = Color.rgb(26, 31, 44), TILE_BOTTOM = Color.rgb(17, 21, 30);
    private static final int BORDER = Color.argb(26, 255, 255, 255);
    private static final int TEXT = Color.rgb(240, 243, 248), DIM = Color.rgb(128, 138, 156), FAINT = Color.rgb(78, 87, 104);
    private static final int GREEN = Color.rgb(34, 227, 160), YELLOW = Color.rgb(255, 197, 61), RED = Color.rgb(255, 90, 95);
    private static final int CYAN = Color.rgb(56, 189, 248), BLUE = Color.rgb(79, 140, 255), PURPLE = Color.rgb(168, 121, 255);

    private static final class Btn {
        final String id, label; final int color; final boolean repeat, hold;
        final RectF r = new RectF();
        Btn(String id, String label, int color, boolean repeat, boolean hold) {
            this.id = id; this.label = label; this.color = color; this.repeat = repeat; this.hold = hold;
        }
    }

    private static final int ORANGE = Color.rgb(255, 140, 66), WHITE = Color.rgb(220, 226, 236);

    private final Btn[] btns = {
            new Btn("vol_down", L.t("Тише", "Vol −"), CYAN, true, false),
            new Btn("mute", L.t("Звук", "Sound"), CYAN, false, false),
            new Btn("vol_up", L.t("Громче", "Vol +"), CYAN, true, false),
            new Btn("mic", L.t("Микрофон", "Mic"), RED, false, false),
            new Btn("bright_down", L.t("Темнее", "Dimmer"), YELLOW, true, false),
            new Btn("bright_up", L.t("Ярче", "Brighter"), YELLOW, true, false),
            new Btn("prev", L.t("Назад", "Prev"), PURPLE, false, false),
            new Btn("play", L.t("Пауза", "Pause"), PURPLE, false, false),
            new Btn("next", L.t("Вперёд", "Next"), PURPLE, false, false),
            new Btn("fan", L.t("Режим", "Mode"), ORANGE, false, false),
            new Btn("kb_light", L.t("Подсветка", "Backlight"), WHITE, false, false),
            new Btn("refresh", L.t("Частота", "Refresh"), GREEN, false, false),
            new Btn("screenshot", L.t("Скриншот", "Screenshot"), GREEN, false, false),
            new Btn("desktop", L.t("Свернуть всё", "Desktop"), BLUE, false, false),
            new Btn("taskmgr", L.t("Диспетчер", "Task Mgr"), BLUE, false, false),
            new Btn("display_off", L.t("Экран выкл", "Screen off"), BLUE, false, false),
            new Btn("lock", L.t("Блокировка", "Lock"), BLUE, false, false),
            new Btn("sleep", L.t("Сон", "Sleep"), RED, false, true),
    };

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final RectF back = new RectF(), padPill = new RectF();
    private Runnable onPad;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final float dp;
    private final Typeface numFace = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final Typeface labelFace = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private Sender sender;
    private Runnable onBack;
    private JSONObject pc;
    private boolean online, paired;
    private Btn pressed;
    private long pressStart;
    private boolean holdFired;
    private float unit;
    private float downX, downY;

    public ButtonsView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
    }

    void setSender(Sender s) { sender = s; }
    void setOnBack(Runnable r) { onBack = r; }
    void setOnPad(Runnable r) { onPad = r; }
    private Runnable onTimer;
    private JSONObject timerInfo;
    private long timerAt;
    void setOnTimer(Runnable r) { onTimer = r; }
    void setTimer(JSONObject t) { timerInfo = t; timerAt = SystemClock.elapsedRealtime(); invalidate(); }

    void update(JSONObject pcState, boolean online, boolean paired) {
        this.pc = pcState;
        this.online = online;
        this.paired = paired;
        invalidate();
    }

    // ---------- touch ----------
    private final Runnable repeater = new Runnable() {
        @Override public void run() {
            if (pressed == null) return;
            if (pressed.repeat) { fire(pressed); h.postDelayed(this, 160); }
            else if (pressed.hold) {
                invalidate();
                if (SystemClock.elapsedRealtime() - pressStart >= 1200 && !holdFired) {
                    holdFired = true;
                    fire(pressed);
                    pressed = null;
                    invalidate();
                } else h.postDelayed(this, 16);
            }
        }
    };

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y;
                pressed = null;
                for (Btn b : btns) if (b.r.contains(x, y)) pressed = b;
                if (pressed != null) {
                    pressStart = SystemClock.elapsedRealtime();
                    holdFired = false;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    if (pressed.repeat) { fire(pressed); h.postDelayed(repeater, 450); }
                    else if (pressed.hold) h.post(repeater);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (pressed != null && (!pressed.r.contains(x, y) || Math.abs(x - downX) > 24 * dp)) cancelPress();
                return true;
            case MotionEvent.ACTION_UP:
                if (Math.abs(x - downX) > getWidth() * 0.18f && Math.abs(y - downY) < Math.abs(x - downX) * 0.6f) {
                    cancelPress();
                    if (x > downX && onBack != null) onBack.run();       // swipe right: dashboard
                    else if (x < downX && onPad != null) onPad.run();    // swipe left: touchpad
                    return true;
                }
                if (pressed != null && !pressed.repeat && !pressed.hold) fire(pressed);
                else if (pressed != null && pressed.hold && !holdFired && onTimer != null
                        && SystemClock.elapsedRealtime() - pressStart < 450) onTimer.run();   // short tap on L.t("Сон", "Sleep"): timer
                else if (pressed == null && back.contains(x, y) && onBack != null) onBack.run();
                else if (pressed == null && padPill.contains(x, y) && onPad != null) onPad.run();
                cancelPress();
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelPress();
                return true;
        }
        return true;
    }

    private void cancelPress() {
        pressed = null;
        h.removeCallbacks(repeater);
        invalidate();
    }

    private void fire(Btn b) {
        if (sender != null) sender.send(b.id);
        if (b.hold) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }

    // ---------- drawing ----------
    private void text(Canvas c, String s, float x, float y, float size, int color, Typeface f, Paint.Align a, float sp) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(size);
        p.setColor(color);
        p.setTypeface(f);
        p.setTextAlign(a);
        p.setLetterSpacing(sp);
        c.drawText(s, x, y, p);
        p.setLetterSpacing(0);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private static int alpha(int color, int a) { return (color & 0x00FFFFFF) | (a << 24); }

    private int pcInt(String k) { return pc == null ? -1 : pc.optInt(k, -1); }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), hgt = getHeight();
        unit = Math.min(w, hgt) * 0.034f;
        p.setShader(new LinearGradient(0, 0, w * 0.3f, hgt, BG_TOP, BG_BOTTOM, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, w, hgt, p);

        float g = 10 * dp;
        float barH = Math.max(44 * dp, Math.min(w, hgt) * 0.1f);
        // top bar: back pill, title, status
        float s = unit * 1.05f;
        float bh = barH - 12 * dp;
        float bw = s * 6.2f;
        back.set(g, g + (barH - bh) / 2, g + bw, g + (barH + bh) / 2);
        p.setShader(null);
        p.setColor(Color.argb(20, 255, 255, 255));
        c.drawRoundRect(back, bh / 2, bh / 2, p);
        text(c, L.t("‹  Панель", "‹  Panel"), back.centerX(), back.centerY() + s * 0.36f, s, TEXT, labelFace, Paint.Align.CENTER, 0);
        text(c, L.t("КНОПКИ FN", "FN KEYS"), back.right + s * 1.3f, back.centerY() + s * 0.36f, s, DIM, labelFace, Paint.Align.LEFT, 0.14f);
        p.setTextSize(s);
        p.setLetterSpacing(0.14f);
        float tx = back.right + s * 1.3f + p.measureText(L.t("КНОПКИ FN", "FN KEYS")) + s * 1.3f;
        p.setLetterSpacing(0);
        p.setTypeface(labelFace);
        float pw = p.measureText(L.t("Тачпад и клавиатура  ›", "Touchpad & keyboard  ›")) + s * 2.4f;
        padPill.set(tx, back.top, tx + pw, back.bottom);
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(alpha(PURPLE, 55));
        c.drawRoundRect(padPill, bh / 2, bh / 2, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(alpha(PURPLE, 170));
        c.drawRoundRect(padPill, bh / 2, bh / 2, p);
        text(c, L.t("Тачпад и клавиатура  ›", "Touchpad & keyboard  ›"), padPill.centerX(), padPill.centerY() + s * 0.36f, s, TEXT, labelFace, Paint.Align.CENTER, 0);
        String st = !online ? L.t("ПК не в сети", "PC offline") : !paired ? L.t("подключи телефон: меню → «Подключить ПК по коду»", "pair the phone: menu → \"Pair a PC with a code\"") : statusLine();
        if (w - g - s * 0.5f - p.measureText(st) < padPill.right + s) st = "";
        text(c, st, w - g - s * 0.5f, back.centerY() + s * 0.36f, s * 0.85f, !online || !paired ? YELLOW : FAINT,
                labelFace, Paint.Align.RIGHT, 0.02f);

        // grid: only the buttons this PC can do
        java.util.List<Btn> shown = new java.util.ArrayList<>();
        for (Btn b : btns) { if (supported(b)) shown.add(b); else b.r.setEmpty(); }
        boolean land = w > hgt;
        int cols = land ? 6 : 3, rows = (shown.size() + cols - 1) / cols;
        float top = g + barH + g;
        float cw = (w - g * (cols + 1)) / cols, ch = (hgt - top - g * rows) / rows;
        for (int i = 0; i < shown.size(); i++) {
            Btn b = shown.get(i);
            int col = i % cols, row = i / cols;
            float l = g + col * (cw + g), t = top + row * (ch + g);
            b.r.set(l, t, l + cw, t + ch);
            drawBtn(c, b);
        }
    }

    /** The agent reports -1 for what the PC lacks: no brightness on a desktop monitor, Lenovo modes only on Lenovo, etc. */
    private boolean supported(Btn b) {
        switch (b.id) {
            case "bright_down": case "bright_up": return pcInt("bright") >= 0;
            case "fan": return pcInt("fan") >= 0;
            case "kb_light": return pcInt("kb") >= 0;
            case "refresh": return pcInt("hz_max") > 60;
            default: return true;
        }
    }

    private String statusLine() {
        int vol = pcInt("vol"), br = pcInt("bright");
        StringBuilder sb = new StringBuilder();
        if (vol >= 0) sb.append(L.t("громкость ", "volume ")).append(vol).append("%");
        if (br >= 0) sb.append(L.t("   ·   яркость ", "   ·   brightness ")).append(br).append("%");
        int m = pcInt("fan");
        if (m >= 1 && m <= 3) sb.append(L.t("   ·   режим ", "   ·   mode ")).append(m == 1 ? L.t("тихий", "quiet") : m == 2 ? L.t("баланс", "balanced") : L.t("мощный", "performance"));
        int f1 = pcInt("fan1"), f2 = pcInt("fan2");
        if (f1 >= 0 && f2 >= 0) sb.append(L.t("   ·   вентиляторы ", "   ·   fans ")).append(f1).append(" / ").append(f2).append(L.t(" об/мин", " rpm"));
        return sb.toString();
    }

    private void drawBtn(Canvas c, Btn b) {
        boolean down = b == pressed;
        boolean active = ("mute".equals(b.id) && pcInt("muted") == 1) || ("mic".equals(b.id) && pcInt("mic_muted") == 1);
        float rad = 18 * dp;
        RectF t = b.r;
        p.setStyle(Paint.Style.FILL);
        if (down) {
            p.setShader(new LinearGradient(0, t.top, 0, t.bottom, alpha(b.color, 90), alpha(b.color, 40), Shader.TileMode.CLAMP));
            p.setShadowLayer(12 * dp, 0, 0, alpha(b.color, 140));
        } else if (active) {
            p.setShader(new LinearGradient(0, t.top, 0, t.bottom, alpha(RED, 70), alpha(RED, 25), Shader.TileMode.CLAMP));
        } else {
            p.setShader(new LinearGradient(0, t.top, 0, t.bottom, TILE_TOP, TILE_BOTTOM, Shader.TileMode.CLAMP));
        }
        c.drawRoundRect(t, rad, rad, p);
        p.clearShadowLayer();
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(down ? alpha(b.color, 160) : BORDER);
        c.drawRoundRect(t, rad, rad, p);

        // hold progress for "sleep"
        if (down && b.hold) {
            float f = Math.min(1f, (SystemClock.elapsedRealtime() - pressStart) / 1200f);
            p.setColor(alpha(b.color, 220));
            p.setStrokeWidth(4 * dp);
            p.setStrokeCap(Paint.Cap.ROUND);
            float in = 6 * dp;
            r.set(t.left + in, t.bottom - in - 2 * dp, t.left + in + (t.width() - 2 * in) * f, t.bottom - in);
            c.drawLine(r.left, r.top, Math.max(r.left + 1, r.right), r.top, p);
            p.setStrokeCap(Paint.Cap.BUTT);
        }

        float icon = Math.min(t.width(), t.height()) * 0.30f;
        float cx = t.centerX(), cy = t.top + t.height() * 0.44f;
        int ic = active ? RED : b.color;
        if ("fan".equals(b.id)) { int m = pcInt("fan"); ic = m == 1 ? CYAN : m == 2 ? WHITE : m == 3 ? RED : DIM; }
        if ("kb_light".equals(b.id) && pcInt("kb") == 0) ic = FAINT;
        if ("kb_light".equals(b.id) && pcInt("kb") == 1) ic = FAINT;
        if ("refresh".equals(b.id) && pcInt("hz") > 0 && pcInt("hz") <= 60) ic = DIM;
        drawIcon(c, b.id, cx, cy, icon, ic, active);

        String label = b.label;
        if ("mute".equals(b.id)) label = pcInt("muted") == 1 ? L.t("Звук выкл", "Muted") : pcInt("vol") >= 0 ? L.t("Звук ", "Sound ") + pcInt("vol") + "%" : L.t("Звук", "Sound");
        if ("mic".equals(b.id)) label = pcInt("mic_muted") == 1 ? L.t("Микрофон выкл", "Mic off") : L.t("Микрофон", "Mic");
        if ("fan".equals(b.id)) { int m = pcInt("fan"); label = m == 1 ? L.t("Тихий", "Quiet") : m == 2 ? L.t("Баланс", "Balanced") : m == 3 ? L.t("Мощный", "Performance") : L.t("Режим", "Mode");
            int rpm = Math.max(pcInt("fan1"), pcInt("fan2"));
            if (rpm > 0) label += " · " + rpm; }
        if ("kb_light".equals(b.id)) { int k = pcInt("kb"); label = k == 0 || k == 1 ? L.t("Подсветка выкл", "Backlight off") : k == 2 ? L.t("Подсветка слабо", "Backlight low") : k == 3 ? L.t("Подсветка ярко", "Backlight high") : L.t("Подсветка", "Backlight"); }
        if ("refresh".equals(b.id)) label = pcInt("hz") > 0 ? L.t("Экран ", "Screen ") + pcInt("hz") + L.t(" Гц", " Hz") : L.t("Частота", "Refresh");
        if ("sleep".equals(b.id)) {
            String tt = DashView.timerText(timerInfo, timerAt);
            label = down && SystemClock.elapsedRealtime() - pressStart > 300 ? L.t("Держи — сон сейчас", "Hold — sleep now") : tt != null ? tt : L.t("Сон · таймер", "Sleep · timer");
            if (tt != null) postInvalidateDelayed(1000);
        }
        float ls = Math.min(unit * 1.0f, t.height() * 0.13f);
        text(c, label, cx, t.bottom - t.height() * 0.13f, ls, TEXT, labelFace, Paint.Align.CENTER, 0.01f);
    }

    // ---------- icons, drawn with simple shapes ----------
    private void drawIcon(Canvas c, String id, float cx, float cy, float s, int color, boolean active) {
        p.setShader(null);
        p.setColor(color);
        p.setStrokeWidth(s * 0.11f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setShadowLayer(s * 0.25f, 0, 0, alpha(color, 120));
        switch (id) {
            case "vol_down": speaker(c, cx - s * 0.25f, cy, s); line(c, cx + s * 0.35f, cy, cx + s * 0.75f, cy); break;
            case "vol_up": speaker(c, cx - s * 0.25f, cy, s); line(c, cx + s * 0.35f, cy, cx + s * 0.75f, cy); line(c, cx + s * 0.55f, cy - s * 0.2f, cx + s * 0.55f, cy + s * 0.2f); break;
            case "mute":
                speaker(c, cx - s * 0.25f, cy, s);
                if (active) { line(c, cx + s * 0.3f, cy - s * 0.25f, cx + s * 0.75f, cy + s * 0.25f); line(c, cx + s * 0.75f, cy - s * 0.25f, cx + s * 0.3f, cy + s * 0.25f); }
                else { arc(c, cx + s * 0.05f, cy, s * 0.35f); arc(c, cx + s * 0.05f, cy, s * 0.62f); }
                break;
            case "mic": mic(c, cx, cy, s); if (active) line(c, cx - s * 0.55f, cy - s * 0.65f, cx + s * 0.55f, cy + s * 0.65f); break;
            case "prev": tri(c, cx + s * 0.1f, cy, s * 0.5f, false); tri(c, cx - s * 0.4f, cy, s * 0.5f, false); break;
            case "next": tri(c, cx - s * 0.1f, cy, s * 0.5f, true); tri(c, cx + s * 0.4f, cy, s * 0.5f, true); break;
            case "play":
                tri(c, cx - s * 0.25f, cy, s * 0.55f, true);
                p.setStyle(Paint.Style.FILL);
                c.drawRoundRect(cx + s * 0.2f, cy - s * 0.45f, cx + s * 0.36f, cy + s * 0.45f, s * 0.05f, s * 0.05f, p);
                c.drawRoundRect(cx + s * 0.5f, cy - s * 0.45f, cx + s * 0.66f, cy + s * 0.45f, s * 0.05f, s * 0.05f, p);
                break;
            case "bright_down": sun(c, cx, cy, s, false); break;
            case "bright_up": sun(c, cx, cy, s, true); break;
            case "screenshot":
                p.setStyle(Paint.Style.STROKE);
                float k = s * 0.65f, m = s * 0.25f;
                line(c, cx - k, cy - k + m, cx - k, cy - k); line(c, cx - k, cy - k, cx - k + m, cy - k);
                line(c, cx + k - m, cy - k, cx + k, cy - k); line(c, cx + k, cy - k, cx + k, cy - k + m);
                line(c, cx - k, cy + k - m, cx - k, cy + k); line(c, cx - k, cy + k, cx - k + m, cy + k);
                line(c, cx + k - m, cy + k, cx + k, cy + k); line(c, cx + k, cy + k, cx + k, cy + k - m);
                c.drawCircle(cx, cy, s * 0.22f, p);
                break;
            case "desktop":
                p.setStyle(Paint.Style.STROKE);
                c.drawRoundRect(cx - s * 0.7f, cy - s * 0.5f, cx + s * 0.7f, cy + s * 0.5f, s * 0.1f, s * 0.1f, p);
                line(c, cx - s * 0.3f, cy + s * 0.15f, cx + s * 0.3f, cy + s * 0.15f);
                break;
            case "taskmgr":
                p.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 4; i++) {
                    float hh = s * (0.35f + 0.25f * ((i * 7) % 4));
                    float x = cx - s * 0.6f + i * s * 0.38f;
                    c.drawRoundRect(x, cy + s * 0.55f - hh, x + s * 0.24f, cy + s * 0.55f, s * 0.05f, s * 0.05f, p);
                }
                break;
            case "display_off":
                p.setStyle(Paint.Style.STROKE);
                c.drawRoundRect(cx - s * 0.7f, cy - s * 0.55f, cx + s * 0.7f, cy + s * 0.3f, s * 0.1f, s * 0.1f, p);
                line(c, cx, cy + s * 0.3f, cx, cy + s * 0.55f); line(c, cx - s * 0.3f, cy + s * 0.55f, cx + s * 0.3f, cy + s * 0.55f);
                line(c, cx - s * 0.2f, cy - s * 0.32f, cx + s * 0.2f, cy + s * 0.08f); line(c, cx + s * 0.2f, cy - s * 0.32f, cx - s * 0.2f, cy + s * 0.08f);
                break;
            case "lock":
                p.setStyle(Paint.Style.STROKE);
                r.set(cx - s * 0.32f, cy - s * 0.75f, cx + s * 0.32f, cy - s * 0.05f);
                c.drawArc(r, 180, 180, false, p);
                line(c, cx - s * 0.32f, cy - s * 0.4f, cx - s * 0.32f, cy - s * 0.1f); line(c, cx + s * 0.32f, cy - s * 0.4f, cx + s * 0.32f, cy - s * 0.1f);
                p.setStyle(Paint.Style.FILL);
                c.drawRoundRect(cx - s * 0.55f, cy - s * 0.1f, cx + s * 0.55f, cy + s * 0.65f, s * 0.12f, s * 0.12f, p);
                break;
            case "fan":
                p.setStyle(Paint.Style.STROKE);
                c.drawCircle(cx, cy, s * 0.72f, p);
                p.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 3; i++) {
                    c.save();
                    c.rotate(i * 120 + (pcInt("fan") == 3 ? 20 : 0), cx, cy);
                    r.set(cx - s * 0.16f, cy - s * 0.6f, cx + s * 0.2f, cy - s * 0.05f);
                    c.drawOval(r, p);
                    c.restore();
                }
                c.drawCircle(cx, cy, s * 0.12f, p);
                break;
            case "kb_light":
                p.setStyle(Paint.Style.STROKE);
                c.drawRoundRect(cx - s * 0.8f, cy - s * 0.42f, cx + s * 0.8f, cy + s * 0.48f, s * 0.12f, s * 0.12f, p);
                p.setStyle(Paint.Style.FILL);
                for (int row = 0; row < 2; row++)
                    for (int q = 0; q < 5; q++) {
                        float kx = cx - s * 0.56f + q * s * 0.28f, ky = cy - s * 0.18f + row * s * 0.25f;
                        c.drawRect(kx - s * 0.07f, ky - s * 0.06f, kx + s * 0.07f, ky + s * 0.06f, p);
                    }
                c.drawRect(cx - s * 0.35f, cy + s * 0.26f, cx + s * 0.35f, cy + s * 0.34f, p);
                break;
            case "refresh": {
                p.setStyle(Paint.Style.STROKE);
                c.drawRoundRect(cx - s * 0.75f, cy - s * 0.55f, cx + s * 0.75f, cy + s * 0.45f, s * 0.1f, s * 0.1f, p);
                Path wave = new Path();
                int n = pcInt("hz") > 60 ? 4 : 2;
                float x0 = cx - s * 0.55f, span = s * 1.1f;
                wave.moveTo(x0, cy - s * 0.05f);
                for (int i = 0; i < n; i++) {
                    float xa = x0 + span * i / n, xb = x0 + span * (i + 0.5f) / n, xc = x0 + span * (i + 1) / n;
                    wave.quadTo((xa + xb) / 2, cy - s * 0.35f, xb, cy - s * 0.05f);
                    wave.quadTo((xb + xc) / 2, cy + s * 0.25f, xc, cy - s * 0.05f);
                }
                c.drawPath(wave, p);
                line(c, cx - s * 0.3f, cy + s * 0.7f, cx + s * 0.3f, cy + s * 0.7f);
                break;
            }
            case "sleep":
                p.setStyle(Paint.Style.FILL);
                Path moon = new Path();
                moon.addCircle(cx, cy, s * 0.6f, Path.Direction.CW);
                Path cut = new Path();
                cut.addCircle(cx + s * 0.32f, cy - s * 0.22f, s * 0.5f, Path.Direction.CW);
                moon.op(cut, Path.Op.DIFFERENCE);
                c.drawPath(moon, p);
                break;
        }
        p.clearShadowLayer();
        p.setStyle(Paint.Style.FILL);
        p.setStrokeCap(Paint.Cap.BUTT);
    }

    private void line(Canvas c, float x1, float y1, float x2, float y2) {
        p.setStyle(Paint.Style.STROKE);
        c.drawLine(x1, y1, x2, y2, p);
    }

    private void arc(Canvas c, float cx, float cy, float rr) {
        p.setStyle(Paint.Style.STROKE);
        r.set(cx - rr, cy - rr, cx + rr, cy + rr);
        c.drawArc(r, -45, 90, false, p);
    }

    private void speaker(Canvas c, float cx, float cy, float s) {
        Path sp = new Path();
        sp.moveTo(cx - s * 0.5f, cy - s * 0.2f);
        sp.lineTo(cx - s * 0.25f, cy - s * 0.2f);
        sp.lineTo(cx + s * 0.1f, cy - s * 0.5f);
        sp.lineTo(cx + s * 0.1f, cy + s * 0.5f);
        sp.lineTo(cx - s * 0.25f, cy + s * 0.2f);
        sp.lineTo(cx - s * 0.5f, cy + s * 0.2f);
        sp.close();
        p.setStyle(Paint.Style.FILL);
        c.drawPath(sp, p);
    }

    private void mic(Canvas c, float cx, float cy, float s) {
        p.setStyle(Paint.Style.FILL);
        c.drawRoundRect(cx - s * 0.2f, cy - s * 0.7f, cx + s * 0.2f, cy + s * 0.15f, s * 0.2f, s * 0.2f, p);
        p.setStyle(Paint.Style.STROKE);
        r.set(cx - s * 0.42f, cy - s * 0.35f, cx + s * 0.42f, cy + s * 0.38f);
        c.drawArc(r, 0, 180, false, p);
        line(c, cx, cy + s * 0.38f, cx, cy + s * 0.65f);
    }

    private void tri(Canvas c, float cx, float cy, float s, boolean right) {
        Path t = new Path();
        float d = right ? 1 : -1;
        t.moveTo(cx - d * s * 0.5f, cy - s * 0.8f);
        t.lineTo(cx + d * s * 0.6f, cy);
        t.lineTo(cx - d * s * 0.5f, cy + s * 0.8f);
        t.close();
        p.setStyle(Paint.Style.FILL);
        c.drawPath(t, p);
    }

    private void sun(Canvas c, float cx, float cy, float s, boolean big) {
        p.setStyle(big ? Paint.Style.FILL : Paint.Style.STROKE);
        c.drawCircle(cx, cy, s * 0.28f, p);
        float r1 = s * 0.45f, r2 = big ? s * 0.75f : s * 0.6f;
        for (int i = 0; i < 8; i++) {
            double a = Math.PI / 4 * i;
            line(c, cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1, cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2);
        }
    }
}

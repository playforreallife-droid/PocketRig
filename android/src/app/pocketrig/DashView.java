package app.pocketrig;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

/** Draws the whole dashboard by hand: gauges, charts and a status strip, with values easing smoothly. */
public class DashView extends View {
    // palette
    private static final int BG_TOP = Color.rgb(13, 17, 26), BG_BOTTOM = Color.rgb(5, 7, 11);
    private static final int TILE_TOP = Color.rgb(24, 29, 41), TILE_BOTTOM = Color.rgb(15, 19, 27);
    private static final int BORDER = Color.argb(26, 255, 255, 255);
    private static final int TRACK = Color.rgb(36, 42, 56);
    private static final int TEXT = Color.rgb(240, 243, 248), DIM = Color.rgb(128, 138, 156), FAINT = Color.rgb(78, 87, 104);
    private static final int GREEN = Color.rgb(34, 227, 160), YELLOW = Color.rgb(255, 197, 61), RED = Color.rgb(255, 90, 95);
    private static final int CYAN = Color.rgb(56, 189, 248), BLUE = Color.rgb(79, 140, 255), PURPLE = Color.rgb(168, 121, 255);

    private static final int[] TEMP_COLORS = {GREEN, GREEN, YELLOW, RED, RED};
    private static final float[] TEMP_POS = {0f, 0.30f, 0.50f, 0.70f, 1f};      // along the 270° arc, 30..100 °C
    private static final int[] FPS_COLORS = {RED, RED, YELLOW, GREEN, CYAN, CYAN};
    private static final float[] FPS_POS = {0f, 0.08f, 0.30f, 0.50f, 0.74f, 1f};
    private static final int HIST = 120;

    private JSONObject data;
    private long lastOk;
    private final float[] fpsHist = new float[HIST], cpuHist = new float[HIST], gpuHist = new float[HIST];
    private int histPos, histCount;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    private final HashMap<String, Float> eased = new HashMap<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat date = new SimpleDateFormat("EE, d MMM", L.LOCALE);
    private final Typeface numFace = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final Typeface labelFace = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface plainFace = Typeface.create("sans-serif", Typeface.NORMAL);
    private Runnable onFn;
    private final RectF fnButton = new RectF();
    private float downX, downY;
    private int phoneBattery = -1;
    private boolean phoneCharging;
    private final SimpleDateFormat dateLong = new SimpleDateFormat("EEEE, d MMMM", L.LOCALE);
    private final Typeface thinFace = Typeface.create("sans-serif-thin", Typeface.NORMAL);
    private final float dp;
    private float unit;          // base text size, scales with the screen
    private boolean animating;

    public DashView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        setLongClickable(true);
    }

    void setOnFn(Runnable r) { onFn = r; }
    private Runnable onAlerts;
    private int alertBadge;
    void setOnAlerts(Runnable r) { onAlerts = r; }
    void setAlertBadge(int n) { if (n != alertBadge) { alertBadge = n; invalidate(); } }
    private JSONObject timerInfo;
    private long timerAt;
    void setTimer(JSONObject t) { timerInfo = t; timerAt = SystemClock.elapsedRealtime(); }

    /** "sleep 29:41" while a laptop sleep/shutdown timer runs, else null. */
    static String timerText(JSONObject t, long receivedAt) {
        if (t == null) return null;
        long left = Math.max(0, t.optLong("left") - (SystemClock.elapsedRealtime() - receivedAt) / 1000);
        String mm = (left / 3600 > 0 ? (left / 3600) + ":" + String.format(Locale.US, "%02d", left / 60 % 60) : String.valueOf(left / 60))
                + ":" + String.format(Locale.US, "%02d", left % 60);
        return ("shutdown".equals(t.optString("do")) ? L.t("выкл ", "off ") : L.t("сон ", "sleep ")) + mm;
    }
    private float phoneTemp = Float.NaN;
    static final float PHONE_HOT = 40f;
    void setPhoneBattery(int level, boolean charging, float tempC) { phoneBattery = level; phoneCharging = charging; phoneTemp = tempC; }

    /** Laptop gone for a while (asleep or off): show the night clock instead of the dashboard. */
    boolean clockMode() { return millisSinceData() > 10_000 || SystemClock.elapsedRealtime() < previewUntil; }

    long millisSinceData() { return lastOk == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - lastOk; }

    private String link = "";

    void update(JSONObject d, String link) {
        this.link = link == null ? "" : link;
        dropFanSpikes(d.optJSONObject("pc"));
        data = d;
        lastOk = SystemClock.elapsedRealtime();
        JSONObject fps = d.optJSONObject("fps");
        fpsHist[histPos] = fps == null ? 0 : (float) fps.optDouble("value", 0);
        cpuHist[histPos] = nan0(num(d, "cpu", "load"));
        gpuHist[histPos] = nan0(num(d, "gpu", "load"));
        downHist[histPos] = nan0(num(d, "net", "down"));
        upHist[histPos] = nan0(num(d, "net", "up"));
        if (isGame(fps)) gameAt = lastOk;
        histPos = (histPos + 1) % HIST;
        histCount = Math.min(HIST, histCount + 1);
        invalidate();
    }

    private final int[] lastRpm = {0, 0};

    /** A fan that is stopping can report nonsense like 7000 rpm for one reading: keep the previous value then. */
    private void dropFanSpikes(JSONObject pc) {
        if (pc == null) return;
        for (int i = 0; i < 2; i++) {
            String key = "fan" + (i + 1);
            int rpm = pc.optInt(key, -1);
            if (rpm <= 6500) { lastRpm[i] = rpm; continue; }
            try { pc.put(key, lastRpm[i]); } catch (org.json.JSONException ignored) { }
        }
    }

    void disconnected(String err) { invalidate(); }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { downX = e.getX(); downY = e.getY(); tapDownAt = SystemClock.elapsedRealtime(); }
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && Math.hypot(e.getX() - downX, e.getY() - downY) > 14 * dp)
            cancelLongPress();                      // a slow swipe is not a long press
        if (e.getActionMasked() == MotionEvent.ACTION_UP && clockMode()
                && SystemClock.elapsedRealtime() - tapDownAt < 350 && Math.hypot(e.getX() - downX, e.getY() - downY) < 30 * dp) {
            demo = (demo + 1) % 8;                  // tap on the night clock: show the next weather animation
            demoUntil = SystemClock.elapsedRealtime() + 60_000;
            if (previewUntil > 0) previewUntil = Math.max(previewUntil, demoUntil);
            invalidate();
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && konamiSwipe(e.getX() - downX, e.getY() - downY)) {
            cancelLongPress();
            return true;                            // this swipe was part of the secret code
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && onAlerts != null && konamiPos == 0) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            float zone = getHeight() * (clockMode() ? 0.4f : 0.16f);          // below it a vertical swipe changes the tile
            if (dy > getHeight() * 0.15f && Math.abs(dx) < Math.abs(dy) * 0.7f && downY < zone) {   // swipe down from the top: alerts
                cancelLongPress();
                onAlerts.run();
                return true;
            }
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && touchedSlot() >= 0) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            int slot = touchedSlot();
            if (slot == videoSlot() && Math.abs(dx) < getWidth() * 0.18f) {      // sideways swipes still turn the page
                cancelLongPress();
                if (Math.hypot(dx, dy) < 14 * dp && SystemClock.elapsedRealtime() - tapDownAt < 350 && onVideoTap != null) onVideoTap.run();
                return true;
            }
            if (Math.abs(dy) > Math.min(getWidth(), getHeight()) * 0.1f && Math.abs(dx) < Math.abs(dy) * 0.7f) {   // up: next tile, down: previous
                cancelLongPress();
                stepTile(slot, dy < 0 ? 1 : -1);
                return true;
            }
            if (Math.hypot(dx, dy) < 14 * dp && SystemClock.elapsedRealtime() - tapDownAt < 350) {
                if ("buttons".equals(tileAt(slot)) && tapLaunch(e.getX(), e.getY())) return true;
                Runnable tap = "timer".equals(tileAt(slot)) ? onTimerTap : "cpu".equals(tileAt(slot)) ? onCpuTap : "mem".equals(tileAt(slot)) ? onMemTap : null;
                if (tap != null) { cancelLongPress(); tap.run(); return true; }
            }
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && !clockMode()) {
            float x = e.getX(), y = e.getY();
            if (downX - x > getWidth() * 0.18f && Math.abs(y - downY) < Math.abs(x - downX) * 0.6f && onFn != null) {   // swipe left: next page
                cancelLongPress();
                onFn.run();                         // horizontal swipe opens the Fn page
                return true;
            }
            if (fnButton.contains(x, y) && onFn != null) { cancelLongPress(); onFn.run(); return true; }
        }
        return super.onTouchEvent(e);
    }

    /** Red "! N" pill at the top centre while there are unseen serious errors (swipe down to read them). */
    @Override
    public void draw(Canvas c) {
        super.draw(c);
        if (alertBadge <= 0) return;
        float s = Math.min(getWidth(), getHeight()) * 0.034f;
        int n10 = alertBadge % 10, n100 = alertBadge % 100;
        String word = !L.RU ? (alertBadge == 1 ? " error" : " errors")
                : n10 == 1 && n100 != 11 ? " ошибка" : n10 >= 2 && n10 <= 4 && (n100 < 12 || n100 > 14) ? " ошибки" : " ошибок";
        String t = "!  " + alertBadge + word + "  ↓";
        p.setTextSize(s * 0.9f);
        p.setTypeface(labelFace);
        float tw = p.measureText(t), bw = tw + s * 1.6f, bh = s * 1.7f, cx = getWidth() / 2f, top = s * 0.5f;
        boolean blink = (SystemClock.uptimeMillis() / 800) % 2 == 0;
        r.set(cx - bw / 2, top, cx + bw / 2, top + bh);
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(alpha(RED, blink ? 235 : 190));
        c.drawRoundRect(r, bh / 2, bh / 2, p);
        text(c, t, cx, top + bh * 0.68f, s * 0.9f, Color.WHITE, labelFace, Paint.Align.CENTER, 0.02f);
        postInvalidateDelayed(800);
    }

    // ---------- secret code: up up down down left right left right ----------
    private static final String KONAMI = "UUDDLRLR";
    private int konamiPos;
    private long konamiAt;
    private Runnable onKonami;
    void setOnKonami(Runnable r) { onKonami = r; }

    /** Feeds one swipe into the code; true when the swipe was consumed by it (so it must not page). */
    private boolean konamiSwipe(float dx, float dy) {
        float min = Math.min(getWidth(), getHeight()) * 0.12f;
        if (Math.max(Math.abs(dx), Math.abs(dy)) < min) return false;
        char dir = Math.abs(dx) > Math.abs(dy) ? (dx < 0 ? 'L' : 'R') : (dy < 0 ? 'U' : 'D');
        long now = SystemClock.elapsedRealtime();
        if (now - konamiAt > 3000) konamiPos = 0;
        konamiAt = now;
        if (dir == KONAMI.charAt(konamiPos)) konamiPos++;
        else konamiPos = dir == 'U' ? 1 : 0;
        if (konamiPos == KONAMI.length()) {
            konamiPos = 0;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (onKonami != null) onKonami.run();
            return true;
        }
        return konamiPos >= 5;           // inside the left/right part of the code
    }

    // ---------- data helpers ----------
    private static float nan0(double v) { return Double.isNaN(v) ? 0 : (float) v; }

    private static double num(JSONObject d, String group, String key) {
        if (d == null) return Double.NaN;
        JSONObject g = d.optJSONObject(group);
        if (g == null || g.isNull(key)) return Double.NaN;
        return g.optDouble(key, Double.NaN);
    }

    private static String str(JSONObject d, String group, String key) {
        JSONObject g = d == null ? null : d.optJSONObject(group);
        return g == null || g.isNull(key) ? "" : g.optString(key, "");
    }

    /** Moves a displayed value a step towards its target, so numbers and gauges glide. */
    private float ease(String key, double target) {
        if (Double.isNaN(target)) { eased.remove(key); return Float.NaN; }
        Float cur = eased.get(key);
        float t = (float) target;
        float v = cur == null ? t : cur + (t - cur) * 0.16f;
        if (Math.abs(t - v) > 0.002f * Math.max(1f, Math.abs(t))) animating = true; else v = t;
        eased.put(key, v);
        return v;
    }

    private boolean stale() { return millisSinceData() > 3000; }

    private static int tempColor(double t) {
        if (Double.isNaN(t)) return DIM;
        return t < 70 ? GREEN : t < 85 ? YELLOW : RED;
    }

    private static int blend(int a, int b, float f) {
        return Color.rgb((int) (Color.red(a) + (Color.red(b) - Color.red(a)) * f),
                (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * f),
                (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f));
    }

    private static int colorAt(float frac, int[] colors, float[] pos) {
        float x = frac * 0.75f;   // the arc covers 3/4 of the circle
        for (int i = 1; i < pos.length; i++)
            if (x <= pos[i]) return blend(colors[i - 1], colors[i], (x - pos[i - 1]) / Math.max(1e-4f, pos[i] - pos[i - 1]));
        return colors[colors.length - 1];
    }

    private static int alpha(int color, int a) { return (color & 0x00FFFFFF) | (a << 24); }

    private static String speed(double bps) {
        if (Double.isNaN(bps)) return "—";
        if (bps >= 1048576) return String.format(Locale.US, L.t("%.1f МБ/с", "%.1f MB/s"), bps / 1048576);
        return String.format(Locale.US, L.t("%.0f КБ/с", "%.0f KB/s"), bps / 1024);
    }

    // ---------- drawing primitives ----------
    private void text(Canvas c, String s, float x, float y, float size, int color, Typeface face, Paint.Align a, float spacing) {
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setTextSize(size);
        // grey captions need more light on a coloured tile or over a picture
        if ((color == DIM || color == FAINT) && (curTint != 0 || curPic != null || (bgPic != 0 || bgColor != 0) && curSolid < 0.85f)) color = blend(color, Color.WHITE, color == DIM ? 0.6f : 0.55f);
        p.setColor(color);
        p.setTypeface(face);
        p.setTextAlign(a);
        p.setLetterSpacing(spacing);
        c.drawText(s, x, y, p);
        p.setLetterSpacing(0);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private float textWidth(String s, float size, Typeface face) {
        p.setTextSize(size);
        p.setTypeface(face);
        p.setLetterSpacing(0);
        return p.measureText(s);
    }

    private float pad(RectF t) { return Math.max(Math.min(12 * dp, unit), Math.min(t.width(), t.height()) * 0.07f); }

    /** Tile background and its header; returns the y where the content may start. */
    private float tile(Canvas c, RectF t, String title, String subtitle, int accent) {
        float rad = 18 * dp;
        p.setStyle(Paint.Style.FILL);
        int top = curTint == 0 ? TILE_TOP : blend(TILE_TOP, curTint, 0.42f), bottom = curTint == 0 ? TILE_BOTTOM : blend(TILE_BOTTOM, curTint, 0.24f);
        p.setColor(Color.BLACK);
        p.setAlpha(Math.round(255 * curSolid));                    // applies to the shader too
        p.setShader(curPic != null ? curPic.over(t) : new LinearGradient(0, t.top, 0, t.bottom, top, bottom, Shader.TileMode.CLAMP));
        p.setFilterBitmap(true);
        c.drawRoundRect(t, rad, rad, p);
        if (curPic != null) {                                   // the numbers must stay readable on any picture
            p.setShader(null);
            p.setColor(Color.argb(Math.round(110 * curSolid), 0, 0, 0));
            c.drawRoundRect(t, rad, rad, p);
        }
        p.setAlpha(255);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(BORDER);
        c.drawRoundRect(t, rad, rad, p);
        if (title == null) return t.top;

        float pd = pad(t), s = unit * 0.78f;
        float y = t.top + pd + s * 0.8f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(accent);
        p.setShadowLayer(6 * dp, 0, 0, accent);
        c.drawCircle(t.left + pd + s * 0.3f, y - s * 0.33f, s * 0.26f, p);
        p.clearShadowLayer();
        text(c, title, t.left + pd + s * 0.95f, y, s, DIM, labelFace, Paint.Align.LEFT, 0.12f);
        if (subtitle != null && !subtitle.isEmpty())
            text(c, subtitle, t.right - pd, y, s, FAINT, labelFace, Paint.Align.RIGHT, 0.04f);
        return y + s * 0.6f;
    }

    private void gauge(Canvas c, float cx, float cy, float rad, float stroke, float frac, int[] colors, float[] pos) {
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(stroke);
        p.setColor(TRACK);
        c.drawArc(r, 135, 270, false, p);

        // ticks around the outside
        p.setStrokeWidth(Math.max(1, stroke * 0.12f));
        p.setColor(FAINT);
        for (int i = 0; i <= 10; i++) {
            double a = Math.toRadians(135 + 27 * i);
            float r1 = rad + stroke * 0.95f, r2 = rad + stroke * (i % 5 == 0 ? 1.45f : 1.2f);
            c.drawLine(cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1,
                    cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2, p);
        }
        if (Float.isNaN(frac)) { p.setStrokeCap(Paint.Cap.BUTT); return; }

        frac = Math.max(0.004f, Math.min(1, frac));
        SweepGradient sg = new SweepGradient(cx, cy, colors, pos);
        Matrix m = new Matrix();
        m.setRotate(130, cx, cy);   // gradient starts just before the arc so the round cap keeps the first colour
        sg.setLocalMatrix(m);
        p.setShader(sg);
        p.setStrokeWidth(stroke);
        p.setShadowLayer(stroke * 0.8f, 0, 0, alpha(colorAt(frac, colors, pos), 170));
        c.drawArc(r, 135, 270 * frac, false, p);
        p.clearShadowLayer();
        p.setShader(null);

        // bright knob at the end of the value arc
        double a = Math.toRadians(135 + 270 * frac);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.WHITE);
        c.drawCircle(cx + (float) Math.cos(a) * rad, cy + (float) Math.sin(a) * rad, stroke * 0.26f, p);
        p.setStrokeCap(Paint.Cap.BUTT);
    }

    private void bar(Canvas c, float l, float top, float w, float h, float frac, int c1, int c2) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(TRACK);
        r.set(l, top, l + w, top + h);
        c.drawRoundRect(r, h / 2, h / 2, p);
        if (Float.isNaN(frac)) return;
        float f = Math.max(0, Math.min(1, frac));
        r.set(l, top, l + Math.max(h, w * f), top + h);
        p.setShader(new LinearGradient(l, 0, l + w, 0, c1, c2, Shader.TileMode.CLAMP));
        p.setShadowLayer(h, 0, 0, alpha(c2, 120));
        c.drawRoundRect(r, h / 2, h / 2, p);
        p.clearShadowLayer();
        p.setShader(null);
    }

    /** Smoothed area chart with a gradient fill fading downwards. */
    private void area(Canvas c, RectF a, RectF tileRect, float[] hist, float max, int color) {
        if (histCount < 2) return;
        float top = 0;
        for (int i = 0; i < histCount; i++) top = Math.max(top, hist[i]);
        max = Math.max(max, top * 1.15f);
        if (max <= 0) return;
        float step = a.width() / (HIST - 1);
        int start = (histPos - histCount + HIST) % HIST;
        Path line = new Path();
        float px = 0, py = 0;
        for (int i = 0; i < histCount; i++) {
            float v = hist[(start + i) % HIST];
            float x = a.right - (histCount - 1 - i) * step;
            float y = a.bottom - a.height() * Math.min(1, v / max);
            if (i == 0) line.moveTo(x, y);
            else line.quadTo(px, py, (px + x) / 2, (py + y) / 2);
            px = x; py = y;
        }
        line.lineTo(px, py);
        Path fill = new Path(line);
        fill.lineTo(a.right, a.bottom);
        fill.lineTo(a.right - (histCount - 1) * step, a.bottom);
        fill.close();
        c.save();
        Path clip = new Path();
        clip.addRoundRect(tileRect, 18 * dp, 18 * dp, Path.Direction.CW);
        c.clipPath(clip);
        c.clipRect(a);
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, a.top, 0, a.bottom, alpha(color, 90), alpha(color, 0), Shader.TileMode.CLAMP));
        c.drawPath(fill, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2 * dp);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(alpha(color, 200));
        c.drawPath(line, p);
        p.setStyle(Paint.Style.FILL);
        c.restore();
    }

    private void chip(Canvas c, float x, float cy, String label, String value, int valueColor, Paint.Align align) {
        float s = unit * 0.78f;
        float labelW = textWidth(label, s, labelFace) * 1.08f;
        float w = labelW + s * 0.7f + textWidth(value, s * 1.15f, numFace) + s * 1.6f;
        float h = s * 2.0f;
        float l = align == Paint.Align.CENTER ? x - w / 2 : align == Paint.Align.RIGHT ? x - w : x;
        r.set(l, cy - h / 2, l + w, cy + h / 2);
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(Color.argb(16, 255, 255, 255));
        c.drawRoundRect(r, h / 2, h / 2, p);
        float tx = l + s * 0.8f;
        text(c, label, tx, cy + s * 0.36f, s, DIM, labelFace, Paint.Align.LEFT, 0.08f);
        text(c, value, tx + labelW + s * 0.7f, cy + s * 0.4f, s * 1.15f, valueColor, numFace, Paint.Align.LEFT, 0);
    }

    // ---------- layout ----------
    @Override
    protected void onDraw(Canvas c) {
        animating = false;
        weatherShown = false;
        float w = getWidth(), h = getHeight();
        unit = Math.min(w, h) * 0.034f;
        if (clockMode()) { drawClock(c, w, h); return; }
        drawBackground(c, w, h);
        curSolid = solid;

        float g = 10 * dp;
        boolean land = w > h;
        float stripH = land ? Math.max(48 * dp, h * 0.115f) : Math.max(56 * dp, h * 0.075f);
        RectF strip = new RectF(g, h - g - stripH, w - g, h - g);
        place(new RectF(g, g, w - g, strip.top - g), g, land);
        int covered = videoSlot();
        if (covered >= 0 && !slotRect[covered].equals(videoRect)) {
            videoRect.set(slotRect[covered]);
            final RectF at = new RectF(videoRect);
            post(() -> { if (onVideoRect != null) onVideoRect.accept(at); });
        }
        for (int i = 0; i < tiles.size(); i++) if (i != covered) drawSlot(c, i);
        drawStrip(c, strip);
        if (stale()) drawOffline(c, w, h);
        if (animating) postInvalidateOnAnimation();
        else if (weatherShown) postInvalidateDelayed(45);
    }

    private boolean weatherShown;

    // ---------- a video over one tile (VideoBox plays it) ----------
    private String videoKind;                           // the tile it covers, null = no video
    private final RectF videoRect = new RectF();
    private java.util.function.Consumer<RectF> onVideoRect;
    private Runnable onVideoTap;

    void setOnVideoRect(java.util.function.Consumer<RectF> r) { onVideoRect = r; }
    void setOnVideoTap(Runnable r) { onVideoTap = r; }
    void setVideo(String kind) { videoKind = kind; videoRect.setEmpty(); invalidate(); }

    /** The covered tile; when it has left the layout, the largest one takes the video over. -1 = no video. */
    private int videoSlot() {
        if (videoKind == null) return -1;
        int i = slotOf(videoKind, -1);
        if (i >= 0) return i;
        i = 0;
        for (int j = 1; j < tiles.size(); j++) if (tiles.get(j).w * tiles.get(j).h > tiles.get(i).w * tiles.get(i).h) i = j;
        return i;
    }

    // ---------- customizable tiles ----------
    static final String[] KINDS = {"auto", "fps", "cpu", "gpu", "mem", "clock", "weather", "net", "timer", "fans", "phone", "buttons"};
    static final String[] KIND_NAMES = {L.t("Умный FPS (без игры — часы)", "Smart FPS (clock when no game runs)"), "FPS",
            L.t("Процессор", "CPU"), L.t("Видеокарта", "GPU"), L.t("Память", "Memory"), L.t("Часы и дата", "Clock and date"), L.t("Погода", "Weather"),
            L.t("Сеть", "Network"), L.t("Таймер ПК", "PC timer"), L.t("Вентиляторы", "Fans"), L.t("Батарея телефона", "Phone battery"),
            L.t("Кнопки запуска", "Launch buttons")};
    // ---------- layout: tiles on a 12 x 6 grid ----------
    static final int COLS = 12, ROWS = 6, MIN_W = 3, MIN_H = 2, MAX_TILES = 8;
    /** kind.x.y.w.h.color.picture.solid, comma separated; color is rrggbb or "-", picture is an id or 0,
     *  solid is 20-100 % or 0 = as set for all tiles; the last two may be left out. The control window on the laptop writes the same format. */
    static final String DEFAULT_LAYOUT = "auto.0.0.4.6.-,cpu.4.0.4.4.-,gpu.8.0.4.4.-,mem.4.4.8.2.-";
    static final String[] COLORS = {"-", "3b82f6", "06b6d4", "10b981", "eab308", "f97316", "ef4444", "ec4899", "8b5cf6", "94a3b8"};
    static final String[] COLOR_NAMES = {L.t("Обычный", "Default"), L.t("Синий", "Blue"), L.t("Бирюзовый", "Teal"), L.t("Зелёный", "Green"), L.t("Жёлтый", "Yellow"),
            L.t("Оранжевый", "Orange"), L.t("Красный", "Red"), L.t("Розовый", "Pink"), L.t("Фиолетовый", "Purple"), L.t("Серый", "Grey")};

    private static final class Tile {
        String kind, color;
        int x, y, w, h;
        long pic;
        int solid;
    }

    /** Null when the text is not a valid layout: unknown or repeated kinds, tiles outside the grid or overlapping. */
    private static java.util.List<Tile> parseLayout(String spec) {
        java.util.List<Tile> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        boolean[][] taken = new boolean[COLS][ROWS];
        try {
            for (String part : spec.split(",")) {
                String[] a = part.split("\\.");
                Tile t = new Tile();
                t.kind = a[0];
                t.x = Integer.parseInt(a[1]); t.y = Integer.parseInt(a[2]); t.w = Integer.parseInt(a[3]); t.h = Integer.parseInt(a[4]);
                t.color = a[5];
                t.pic = a.length > 6 ? Long.parseLong(a[6]) : 0;
                t.solid = a.length > 7 ? Integer.parseInt(a[7]) : 0;
                if (a.length > 8 || t.pic < 0 || t.solid != 0 && (t.solid < 20 || t.solid > 100) || !java.util.Arrays.asList(KINDS).contains(t.kind) || !seen.add(t.kind) || !t.color.matches("-|[0-9a-f]{6}")
                        || t.x < 0 || t.y < 0 || t.w < MIN_W || t.h < MIN_H || t.x + t.w > COLS || t.y + t.h > ROWS) return null;
                for (int i = t.x; i < t.x + t.w; i++) for (int j = t.y; j < t.y + t.h; j++) {
                    if (taken[i][j]) return null;
                    taken[i][j] = true;
                }
                out.add(t);
            }
        } catch (RuntimeException e) { return null; }
        return out.size() > MAX_TILES ? null : out;
    }

    /** Layout with the default sizes for the four kinds that versions before 6.7 saved. */
    static String fromOldTiles(String old) {
        String[] a = old == null ? new String[0] : old.split(","), d = DEFAULT_LAYOUT.split(",");
        if (a.length != 4) return DEFAULT_LAYOUT;
        for (int i = 0; i < 4; i++) d[i] = a[i] + d[i].substring(d[i].indexOf('.'));
        String s = String.join(",", d);
        return parseLayout(s) == null ? DEFAULT_LAYOUT : s;
    }

    // screen background: colour, picture, and how solid the tiles are
    private int bgColor;                    // 0 = the usual dark gradient
    private float solid = 1f, curSolid = 1f;        // for all tiles, for the tile being drawn
    private long bgPic;
    private int curTint;                    // colour of the tile being drawn, 0 = none
    private Picture curPic;                 // its picture, null = none

    /** A picture from the laptop, ready to fill any rectangle. */
    private static final class Picture {
        final android.graphics.Bitmap b;
        final android.graphics.BitmapShader shader;
        private final android.graphics.Matrix m = new android.graphics.Matrix();

        Picture(android.graphics.Bitmap b) {
            this.b = b;
            shader = new android.graphics.BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }

        /** Fills the rectangle and cuts what sticks out. */
        Shader over(RectF t) {
            float k = Math.max(t.width() / b.getWidth(), t.height() / b.getHeight());
            m.setScale(k, k);
            m.postTranslate(t.centerX() - b.getWidth() * k / 2, t.centerY() - b.getHeight() * k / 2);
            shader.setLocalMatrix(m);
            return shader;
        }
    }

    private final java.util.Map<Long, Picture> pictures = new java.util.HashMap<>();

    void setPicture(long id, android.graphics.Bitmap b) { pictures.put(id, new Picture(b)); invalidate(); }
    boolean hasPicture(long id) { return pictures.containsKey(id); }
    /** Forgets the pictures that are not in use any more; true when there were any. */
    boolean keepPictures(java.util.Set<Long> ids) { return pictures.keySet().retainAll(ids); }

    /** Pictures the current look needs, loaded or not. */
    java.util.Set<Long> neededPictures() {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (Tile t : tiles) if (t.pic != 0) ids.add(t.pic);
        if (bgPic != 0) ids.add(bgPic);
        if (hasTile("buttons")) for (Launch b : launches) if (b.pic != 0) ids.add(b.pic);
        return ids;
    }

    void setLook(String color, int opacity, long picture) {
        bgPic = picture;
        bgColor = color != null && color.matches("[0-9a-f]{6}") ? 0xFF000000 | Integer.parseInt(color, 16) : 0;
        solid = Math.max(20, Math.min(100, opacity)) / 100f;
        invalidate();
    }

    private void drawBackground(Canvas c, float w, float h) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        int top = bgColor == 0 ? BG_TOP : blend(BG_TOP, bgColor, 0.45f), bottom = bgColor == 0 ? BG_BOTTOM : blend(BG_BOTTOM, bgColor, 0.22f);
        p.setShader(new LinearGradient(0, 0, w * 0.3f, h, top, bottom, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        Picture pic = pictures.get(bgPic);
        if (pic == null) return;
        r.set(0, 0, w, h);
        p.setFilterBitmap(true);
        p.setShader(pic.over(r));
        c.drawRect(r, p);
        p.setShader(null);
    }

    /** Where every tile goes: the grid in landscape, an automatic one or two column list in portrait. */
    private void place(RectF area, float g, boolean land) {
        int n = tiles.size();
        for (int i = 0; i < n; i++) {
            Tile t = tiles.get(i);
            if (land) {
                float cw = (area.width() + g) / COLS, ch = (area.height() + g) / ROWS;
                slotRect[i].set(area.left + t.x * cw, area.top + t.y * ch, area.left + (t.x + t.w) * cw - g, area.top + (t.y + t.h) * ch - g);
            } else {
                int cols = n > 4 ? 2 : 1, rows = (n + cols - 1) / cols, row = i / cols, col = i % cols;
                float cw = (area.width() + g) / cols, ch = (area.height() + g) / rows;
                boolean alone = cols == 2 && i == n - 1 && col == 0;
                slotRect[i].set(area.left + col * cw, area.top + row * ch, alone ? area.right : area.left + (col + 1) * cw - g, area.top + (row + 1) * ch - g);
            }
        }
    }

    /** Text and gauges follow the tile size: smaller in small tiles, larger in big ones. */
    private static float scaleFor(RectF t, float unit) {
        float k = t.width() > t.height() * 2.6f ? Math.min(t.height() / (7.6f * unit), t.width() / (20 * unit))
                : Math.min(t.width() / (20.5f * unit), t.height() / (14.5f * unit));
        return Math.max(0.6f, Math.min(1.6f, k));
    }

    /** Programs that draw frames but are not games: smart FPS keeps showing the clock for them. */
    private static final java.util.Set<String> NOT_GAMES = new java.util.HashSet<>(java.util.Arrays.asList(
            "chrome", "msedge", "firefox", "opera", "brave", "browser", "yandex", "vivaldi", "msedgewebview2", "explorer", "claude", "telegram",
            "discord", "steam", "steamwebhelper", "code", "windowsterminal", "applicationframehost", "searchhost", "shellexperiencehost",
            "startmenuexperiencehost", "taskmgr", "vlc", "spotify", "whatsapp", "viber", "rustdesk", "notepad", "winword", "excel", "obs64", "scrcpy"));
    private static final long SLIDE_MS = 230;
    private static final int[] BAT_COLORS = {RED, RED, YELLOW, GREEN, GREEN};
    private static final float[] BAT_POS = {0f, 0.12f, 0.27f, 0.42f, 1f};

    private java.util.List<Tile> tiles = parseLayout(DEFAULT_LAYOUT);
    private final RectF[] slotRect = new RectF[MAX_TILES];
    { for (int i = 0; i < MAX_TILES; i++) slotRect[i] = new RectF(); }
    private final String[] shown = new String[MAX_TILES], sliding = new String[MAX_TILES];
    private final long[] slideAt = new long[MAX_TILES];
    private final int[] slideDir = new int[MAX_TILES];
    { java.util.Arrays.fill(slideDir, 1); }
    private final WeatherScene[] tileScene = new WeatherScene[MAX_TILES];
    private final Path slotClip = new Path();
    private long gameAt;
    private final float[] downHist = new float[HIST], upHist = new float[HIST];
    private Runnable onTilesChanged, onTimerTap, onCpuTap, onMemTap;
    void setOnLoadTap(Runnable cpu, Runnable mem) { onCpuTap = cpu; onMemTap = mem; }

    void setOnTilesChanged(Runnable r) { onTilesChanged = r; }
    void setOnTimerTap(Runnable r) { onTimerTap = r; }
    String tileAt(int i) { return tiles.get(i).kind; }
    boolean hasTile(String kind) { return slotOf(kind, -1) >= 0; }
    String colorAt(int i) { return tiles.get(i).color; }
    boolean hasPictureAt(int i) { return tiles.get(i).pic != 0; }
    void setTileColor(int i, String color) { tiles.get(i).color = color; tiles.get(i).pic = 0; tilesChanged(); }

    String layout() {
        StringBuilder b = new StringBuilder();
        for (Tile t : tiles)
            b.append(b.length() == 0 ? "" : ",").append(t.kind).append('.').append(t.x).append('.').append(t.y).append('.')
                    .append(t.w).append('.').append(t.h).append('.').append(t.color).append('.').append(t.pic).append('.').append(t.solid);
        return b.toString();
    }

    void setLayout(String spec) {
        java.util.List<Tile> t = spec == null ? null : parseLayout(spec);
        tiles = t != null ? t : parseLayout(DEFAULT_LAYOUT);
        java.util.Arrays.fill(shown, null);             // no slide animation: the tiles themselves moved
        java.util.Arrays.fill(sliding, null);
        invalidate();
    }

    /** Fan speeds are not reported by every PC: the fans tile is offered only where they are. */
    boolean available(String kind) { return !"fans".equals(kind) || num(data, "pc", "fan1") >= 0 || num(data, "pc", "fan2") >= 0; }

    private int slotOf(String kind, int except) {
        for (int i = 0; i < tiles.size(); i++) if (i != except && tiles.get(i).kind.equals(kind)) return i;
        return -1;
    }

    /** Tile under the finger of the current touch, or -1 (status strip, night clock). */
    int touchedSlot() {
        if (clockMode()) return -1;
        for (int i = 0; i < tiles.size(); i++) if (slotRect[i].contains(downX, downY)) return i;
        return -1;
    }

    /** Puts a kind into a tile; when another tile already shows it, the two swap. */
    void setTile(int i, String kind) {
        int other = slotOf(kind, i);
        if (other >= 0) tiles.get(other).kind = tiles.get(i).kind;
        tiles.get(i).kind = kind;
        tilesChanged();
    }

    /** Next (dir 1) or previous (-1) kind that no other tile shows. */
    private void stepTile(int i, int dir) {
        int k = java.util.Arrays.asList(KINDS).indexOf(tiles.get(i).kind);
        do k = (k + dir + KINDS.length) % KINDS.length; while (slotOf(KINDS[k], i) >= 0 || !available(KINDS[k]));
        tiles.get(i).kind = KINDS[k];
        slideDir[i] = dir;
        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
        tilesChanged();
    }

    private void tilesChanged() {
        if (onTilesChanged != null) onTilesChanged.run();
        invalidate();
    }

    private static boolean isGame(JSONObject fps) {
        if (fps == null) return false;
        String app = fps.optString("app", "").toLowerCase(Locale.ROOT);
        if (app.endsWith(".exe")) app = app.substring(0, app.length() - 4);
        return !app.isEmpty() && !NOT_GAMES.contains(app);
    }

    /** What the tile really shows now: smart FPS turns into the clock (or weather) while no game runs. */
    private String resolve(int i) {
        if (!"auto".equals(tiles.get(i).kind)) return tiles.get(i).kind;
        if (gameAt != 0 && SystemClock.elapsedRealtime() - gameAt < 10_000) return "fps";
        if (slotOf("clock", i) < 0) return "clock";
        if (weather != null && slotOf("weather", i) < 0) return "weather";
        return "fps";
    }

    private void drawSlot(Canvas c, int i) {
        RectF t = slotRect[i];
        String color = tiles.get(i).color;
        float base = unit;
        curTint = "-".equals(color) ? 0 : 0xFF000000 | Integer.parseInt(color, 16);
        curPic = pictures.get(tiles.get(i).pic);
        curSolid = tiles.get(i).solid == 0 ? solid : tiles.get(i).solid / 100f;
        unit = base * scaleFor(t, base);
        drawSlotContent(c, i, t);
        unit = base;
        curTint = 0;
        curPic = null;
        curSolid = solid;
    }

    private void drawSlotContent(Canvas c, int i, RectF t) {
        String kind = resolve(i);
        long now = SystemClock.elapsedRealtime();
        if (shown[i] == null) shown[i] = kind;
        if (!kind.equals(shown[i])) {
            sliding[i] = shown[i];
            shown[i] = kind;
            slideAt[i] = now;
        }
        float f = sliding[i] == null ? 1 : (now - slideAt[i]) / (float) SLIDE_MS;
        if (f >= 1) {
            sliding[i] = null;
            slideDir[i] = 1;
            drawKind(c, i, kind, t);
            return;
        }
        f = 1 - (1 - f) * (1 - f) * (1 - f);
        animating = true;
        float h = t.height();
        c.save();
        slotClip.reset();
        slotClip.addRoundRect(t, 18 * dp, 18 * dp, Path.Direction.CW);
        c.clipPath(slotClip);
        c.translate(0, -slideDir[i] * f * h);
        drawKind(c, i, sliding[i], t);
        c.translate(0, slideDir[i] * h);
        drawKind(c, i, kind, t);
        c.restore();
    }

    private boolean smartLabel;             // the tile being drawn gets the "waiting for a game" caption on top

    private void drawKind(Canvas c, int i, String kind, RectF t) {
        smartLabel = "auto".equals(tiles.get(i).kind) && ("clock".equals(kind) || "weather".equals(kind));
        switch (kind) {
            case "cpu": drawChip(c, t, L.t("ПРОЦЕССОР", "CPU"), "cpu", BLUE, cpuHist); break;
            case "gpu": drawChip(c, t, L.t("ВИДЕОКАРТА", "GPU"), "gpu", PURPLE, gpuHist); break;
            case "mem": drawMem(c, t); break;
            case "clock": drawClockTile(c, t); break;
            case "weather": drawWeatherTile(c, i, t); break;
            case "net": drawNetTile(c, t); break;
            case "timer": drawTimerTile(c, t); break;
            case "fans": drawFansTile(c, t); break;
            case "phone": drawPhoneTile(c, t); break;
            case "buttons": drawButtonsTile(c, t); break;
            default: drawFps(c, t);
        }
        if (smartLabel) {                                       // tells smart FPS from the plain clock
            float pd = pad(t), s = unit * 0.78f, y = t.top + pd + s * 0.8f;
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(GREEN);
            c.drawCircle(t.left + pd + s * 0.3f, y - s * 0.33f, s * 0.26f, p);
            text(c, L.t("FPS  ·  ЖДЁТ ИГРУ", "FPS  ·  WAITING FOR A GAME"), t.left + pd + s * 0.95f, y, s, DIM, labelFace, Paint.Align.LEFT, 0.12f);
        }
    }

    /** Largest size up to max at which the text fits the width. */
    private float fit(String s, float max, float width, Typeface face) {
        return Math.min(max, max * width / Math.max(1, textWidth(s, max, face)));
    }

    private void centered(Canvas c, String s, float cx, float y, float size, float width, int color, Typeface face) {
        text(c, s, cx, y, fit(s, size, width, face), color, face, Paint.Align.CENTER, 0);
    }

    private void drawClockTile(Canvas c, RectF t) {
        tile(c, t, null, null, 0);
        Date now = new Date();
        String tm = clock.format(now), d = dateLong.format(now);
        d = d.substring(0, 1).toUpperCase(L.LOCALE) + d.substring(1);
        float w = t.width() - 2 * pad(t), cx = t.centerX();
        if (t.width() > t.height() * 2.6f) {                    // short wide tile: the date goes beside the time
            float b = t.height() * 0.6f, cy = t.centerY(), x = t.left + t.width() * 0.54f, rw = t.right - pad(t) - x;
            text(c, tm, t.left + t.width() * 0.27f, cy + b * 0.36f, b, TEXT, thinFace, Paint.Align.CENTER, 0);
            boolean wxOn = weather != null;
            text(c, d, x, cy + unit * (wxOn ? -0.3f : 0.45f), fit(d, unit * 1.35f, rw, labelFace), DIM, labelFace, Paint.Align.LEFT, 0);
            if (wxOn) {
                String ws = deg(weather.optDouble("temp")) + "  " + describe(weather.optInt("code"));
                text(c, ws, x, cy + unit * 1.6f, fit(ws, unit * 1.1f, rw, labelFace), FAINT, labelFace, Paint.Align.LEFT, 0);
            }
            return;
        }
        float big = fit(tm, t.height() * 0.5f, w * 0.94f, thinFace), ds = unit * 1.3f;
        String wx = weather == null ? null : deg(weather.optDouble("temp")) + "  " + describe(weather.optInt("code"));
        float total = big * 0.72f + ds * 1.7f + (wx == null ? 0 : ds * 1.5f);
        float y = t.centerY() - total / 2, head = t.top + pad(t) + unit * 1.3f;
        if (smartLabel && y < head) {                           // small tile: keep clear of the caption
            float room = t.bottom - pad(t) * 0.8f - head, k = Math.min(1, room / total);
            big *= k; ds *= k; total *= k;
            y = head + (room - total) / 2;
        }
        y += big * 0.72f;
        text(c, tm, cx, y, big, TEXT, thinFace, Paint.Align.CENTER, 0);
        y += ds * 1.7f;
        centered(c, d, cx, y, ds, w, DIM, labelFace);
        if (wx != null) centered(c, wx, cx, y + ds * 1.5f, ds * 0.8f, w, FAINT, labelFace);
    }

    // ---------- launch buttons ----------
    /** A program, file or site on the laptop; what it opens is known only there. */
    private static final class Launch {
        String id, name;
        long pic;
        boolean full;                       // the picture fills the button, otherwise it is an icon
        int state;                          // 1 sent, 2 started, 3 failed
        long stateAt;
        final RectF r = new RectF();
    }

    private java.util.List<Launch> launches = new java.util.ArrayList<>();
    private java.util.function.Consumer<String> onLaunch;

    void setOnLaunch(java.util.function.Consumer<String> r) { onLaunch = r; }

    void setLaunches(org.json.JSONArray a) {
        java.util.List<Launch> list = new java.util.ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Launch b = new Launch();
            b.id = o.optString("id");
            b.name = o.optString("name");
            b.pic = o.optLong("pic");
            b.full = o.optBoolean("full");
            for (Launch old : launches) if (old.id.equals(b.id)) { b.state = old.state; b.stateAt = old.stateAt; }
            list.add(b);
        }
        launches = list;
        invalidate();
    }

    void setLaunchState(String id, int state) {
        for (Launch b : launches) if (b.id.equals(id)) { b.state = state; b.stateAt = SystemClock.elapsedRealtime(); }
        invalidate();
    }

    private boolean tapLaunch(float x, float y) {
        for (Launch b : launches) {
            if (!b.r.contains(x, y)) continue;
            cancelLongPress();
            if (b.state == 1 && SystemClock.elapsedRealtime() - b.stateAt < 1500) return true;     // already on its way
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            setLaunchState(b.id, 1);
            if (onLaunch != null) onLaunch.accept(b.id);
            return true;
        }
        return false;
    }

    /** The text, cut with an ellipsis when even a slightly smaller size does not fit. */
    private void label(Canvas c, String s, float x, float y, float size, float width, int color, Paint.Align align) {
        float k = Math.max(size * 0.8f, fit(s, size, width, labelFace));
        if (textWidth(s, k, labelFace) > width) {
            int n = s.length();
            while (n > 1 && textWidth(s.substring(0, n).trim() + "…", k, labelFace) > width) n--;
            s = s.substring(0, n).trim() + "…";
        }
        text(c, s, x, y, k, color, labelFace, align, 0);
    }

    private void drawButtonsTile(Canvas c, RectF t) {
        tile(c, t, null, null, 0);
        int n = launches.size();
        if (n == 0) {
            float w = t.width() - 2 * pad(t);
            centered(c, L.t("Кнопок пока нет", "No buttons yet"), t.centerX(), t.centerY() - unit * 0.3f, unit * 1.4f, w, TEXT, labelFace);
            centered(c, L.t("добавь их в окне PocketRig на компьютере", "add them in the PocketRig window on the PC"), t.centerX(), t.centerY() + unit * 1.4f, unit * 0.95f, w, DIM, labelFace);
            return;
        }
        float pd = Math.min(10 * dp, pad(t)), g = 7 * dp, w = t.width() - 2 * pd, h = t.height() - 2 * pd;
        int cols = 1;
        float best = 0;
        for (int k = 1; k <= n; k++) {                          // the grid with the largest buttons
            int rows = (n + k - 1) / k;
            float cw = (w - (k - 1) * g) / k, ch = (h - (rows - 1) * g) / rows, score = Math.min(cw, ch * 1.15f);
            if (score > best) { best = score; cols = k; }
        }
        int rows = (n + cols - 1) / cols;
        float cw = (w - (cols - 1) * g) / cols, ch = (h - (rows - 1) * g) / rows;
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < n; i++) {
            Launch b = launches.get(i);
            float x = t.left + pd + (i % cols) * (cw + g), y = t.top + pd + (i / cols) * (ch + g);
            b.r.set(x, y, x + cw, y + ch);
            drawLaunch(c, b, now);
        }
    }

    private void drawLaunch(Canvas c, Launch b, long now) {
        RectF q = b.r;
        float rad = Math.min(12 * dp, q.height() * 0.25f), w = q.width(), h = q.height(), size = Math.min(unit * 1.15f, h * 0.24f);
        size = Math.max(size, Math.min(9 * dp, h * 0.3f));
        Picture pic = pictures.get(b.pic);
        boolean active = b.state != 0 && now - b.stateAt < (b.state == 1 ? 4000 : 1300);
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        if (pic != null && b.full) {
            p.setColor(Color.BLACK);
            p.setFilterBitmap(true);
            p.setShader(pic.over(q));
            c.drawRoundRect(q, rad, rad, p);
            p.setShader(new LinearGradient(0, q.bottom - size * 2.6f, 0, q.bottom, 0, 0xC0000000, Shader.TileMode.CLAMP));     // under the name
            c.drawRoundRect(q, rad, rad, p);
            p.setShader(null);
            label(c, b.name, q.centerX(), q.bottom - size * 0.65f, size, w - size, TEXT, Paint.Align.CENTER);
        } else {
            p.setColor(Color.argb(active ? 48 : 22, 255, 255, 255));
            c.drawRoundRect(q, rad, rad, p);
            boolean wide = w > h * 1.9f;
            float ic = wide ? Math.min(h * 0.62f, w * 0.3f) : Math.min(w * 0.62f, h - size * 2.5f);
            float ix = wide ? q.left + h * 0.2f : q.centerX() - ic / 2, iy = wide ? q.centerY() - ic / 2 : q.top + (h - size * 1.75f - ic) / 2;
            r.set(ix, iy, ix + ic, iy + ic);
            if (pic != null) {
                float k = Math.min(ic / pic.b.getWidth(), ic / pic.b.getHeight()), pw = pic.b.getWidth() * k / 2, ph = pic.b.getHeight() * k / 2;
                float mx = r.centerX(), my = r.centerY();
                r.set(mx - pw, my - ph, mx + pw, my + ph);
                p.setColor(Color.BLACK);
                p.setFilterBitmap(true);
                c.drawBitmap(pic.b, null, r, p);
            } else {                                            // a site has no icon: its first letter
                p.setColor(Color.argb(70, 56, 189, 248));
                c.drawCircle(r.centerX(), r.centerY(), ic / 2, p);
                String first = b.name.isEmpty() ? "?" : b.name.substring(0, 1).toUpperCase(new Locale("ru"));
                text(c, first, r.centerX(), r.centerY() + ic * 0.19f, ic * 0.52f, TEXT, labelFace, Paint.Align.CENTER, 0);
            }
            if (wide) { float x = ix + ic + h * 0.18f; label(c, b.name, x, q.centerY() + size * 0.42f, size * 1.15f, q.right - h * 0.15f - x, TEXT, Paint.Align.LEFT); }
            else label(c, b.name, q.centerX(), q.bottom - size * 0.75f, size, w - size * 0.7f, TEXT, Paint.Align.CENTER);
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(active ? 2.5f * dp : dp);
        p.setColor(!active ? BORDER : b.state == 1 ? CYAN : b.state == 2 ? GREEN : RED);
        c.drawRoundRect(q, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
        if (active) postInvalidateDelayed(200);
    }

    private void drawTileSky(Canvas c, int i, RectF t) {
        weatherShown = true;
        if (tileScene[i] == null) tileScene[i] = new WeatherScene(dp * 0.7f);
        if (curSolid < 1) c.saveLayerAlpha(t, Math.round(255 * curSolid));
        else c.save();
        slotClip.reset();
        slotClip.addRoundRect(t, 18 * dp, 18 * dp, Path.Direction.CW);
        c.clipPath(slotClip);
        c.translate(t.left, t.top);
        tileScene[i].draw(c, (int) t.width() + 1, (int) t.height() + 1, WeatherScene.typeFor(weather.optInt("code", 0)),
                weather.optBoolean("day", true), (float) weather.optDouble("wind", 5), WeatherScene.moonPhase(System.currentTimeMillis()));
        c.restore();
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(Color.argb(Math.round(38 * curSolid), 110, 140, 190));              // the scene is tuned for a dark room: lift it to the other tiles
        c.drawRoundRect(t, 18 * dp, 18 * dp, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp);
        p.setColor(BORDER);
        c.drawRoundRect(t, 18 * dp, 18 * dp, p);
    }

    private void drawWeatherTile(Canvas c, int i, RectF t) {
        if (weather == null) {
            tile(c, t, L.t("ПОГОДА", "WEATHER"), null, CYAN);
            centered(c, weatherNote != null ? weatherNote : L.t("Город задаётся в меню приложения", "Set your city in the app menu"), t.centerX(), t.centerY() + unit * 0.4f,
                    unit, t.width() - 2 * pad(t), DIM, labelFace);
            return;
        }
        if (curTint != 0 || curPic != null) tile(c, t, null, null, 0);          // own colour or picture instead of the sky
        else drawTileSky(c, i, t);

        String temp = deg(weather.optDouble("temp")), what = describe(weather.optInt("code"));
        String feels = L.t("ощущается ", "feels like ") + deg(weather.optDouble("feels")) + L.t("  ·  ветер ", "  ·  wind ") + Math.round(weather.optDouble("wind") / 3.6) + L.t(" м/с", " m/s");
        String today = L.t("сегодня ", "today ") + deg(weather.optDouble("tmin")) + " … " + deg(weather.optDouble("tmax"));
        String tom = L.t("завтра ", "tomorrow ") + deg(weather.optDouble("t2min")) + " … " + deg(weather.optDouble("t2max"));
        int soft = Color.rgb(190, 200, 217);
        float pd = pad(t);
        if (t.width() > t.height() * 2.6f) {
            float big = t.height() * 0.5f, cy = t.centerY();
            float left = t.left + t.width() * 0.26f, x = t.left + t.width() * 0.46f, w = t.right - pd - x;
            text(c, temp, left, cy + big * 0.35f, big, TEXT, thinFace, Paint.Align.CENTER, 0);
            text(c, what, x, cy - unit * 1.3f, fit(what, unit * 1.35f, w, labelFace), TEXT, labelFace, Paint.Align.LEFT, 0);
            text(c, feels, x, cy + unit * 0.4f, fit(feels, unit * 0.95f, w, labelFace), soft, labelFace, Paint.Align.LEFT, 0);
            String both = today + "   ·   " + tom;
            text(c, both, x, cy + unit * 2.0f, fit(both, unit * 0.95f, w, labelFace), soft, labelFace, Paint.Align.LEFT, 0);
        } else {
            float w = t.width() - 2 * pd, cx = t.centerX();
            float big = fit(temp, t.height() * 0.3f, w * 0.7f, thinFace);
            float total = big * 0.72f + unit * 6.9f, y = t.centerY() - total / 2 + big * 0.72f;
            text(c, temp, cx, y, big, TEXT, thinFace, Paint.Align.CENTER, 0);
            centered(c, what, cx, y += unit * 2.1f, unit * 1.3f, w, TEXT, labelFace);
            centered(c, feels, cx, y += unit * 1.7f, unit * 0.95f, w, soft, labelFace);
            centered(c, today, cx, y += unit * 1.5f, unit * 0.95f, w, soft, labelFace);
            centered(c, tom, cx, y + unit * 1.5f, unit * 0.95f, w, soft, labelFace);
        }
    }

    private void drawNetTile(Canvas c, RectF t) {
        float top = tile(c, t, L.t("СЕТЬ", "NETWORK"), null, CYAN), pd = pad(t);
        float areaH = t.height() * 0.3f, max = 100 * 1024;
        for (int i = 0; i < histCount; i++) max = Math.max(max, Math.max(downHist[i], upHist[i]) * 1.15f);
        RectF chart = new RectF(t.left, t.bottom - areaH, t.right, t.bottom);
        area(c, chart, t, downHist, max, CYAN);
        area(c, chart, t, upHist, max, PURPLE);
        String[] v = {speed(num(data, "net", "down")), speed(num(data, "net", "up"))}, label = {L.t("ЗАГРУЗКА", "DOWNLOAD"), L.t("ОТДАЧА", "UPLOAD")};
        boolean wide = t.width() > t.height() * 1.8f;
        float cw = wide ? (t.width() - 2 * pd) / 2 : t.width() - 2 * pd, ch = (chart.top - top - unit * 0.5f) / (wide ? 1 : 2);
        top += unit * 0.5f;
        for (int i = 0; i < 2; i++) {
            float x = t.left + pd + (wide ? i * cw : 0), cy = top + ch * (wide ? 0.5f : i + 0.5f);
            float s = Math.min(unit * 2.3f, ch * 0.45f), ax = s * 0.75f + s * 0.45f;
            s = fit(L.t("000.0 МБ/с", "000.0 MB/s"), s, cw - ax, numFace);
            text(c, label[i], x, cy - s * 0.55f, unit * 0.72f, DIM, labelFace, Paint.Align.LEFT, 0.12f);
            float tx = arrow(c, x, cy + s * 0.28f, s * 0.9f, i == 0, i == 0 ? CYAN : PURPLE);
            text(c, v[i], tx, cy + s * 0.65f, s, TEXT, numFace, Paint.Align.LEFT, 0);
        }
    }

    private void drawTimerTile(Canvas c, RectF t) {
        float top = tile(c, t, L.t("ТАЙМЕР ПК", "PC TIMER"), null, PURPLE);
        float w = t.width() - 2 * pad(t), cx = t.centerX(), cy = (top + t.bottom) / 2;
        String tt = timerText(timerInfo, timerAt);
        if (tt == null) {
            centered(c, L.t("Не запущен", "Not running"), cx, cy - unit * 0.1f, unit * 1.6f, w, TEXT, labelFace);
            centered(c, L.t("нажми, чтобы поставить", "tap to set it"), cx, cy + unit * 1.7f, unit * 0.95f, w, DIM, labelFace);
            return;
        }
        String left = tt.substring(tt.indexOf(' ') + 1);
        float big = fit(left, (t.bottom - top) * 0.45f, w * 0.85f, numFace);
        text(c, left, cx, cy + big * 0.2f, big, TEXT, numFace, Paint.Align.CENTER, 0);
        centered(c, "shutdown".equals(timerInfo.optString("do")) ? L.t("до выключения", "until shutdown") : L.t("до сна", "until sleep"), cx, cy + big * 0.2f + unit * 1.7f, unit * 1.1f, w, PURPLE, labelFace);
    }

    /** A gauge with a caption: beside it in a wide cell, below it in a narrow one. */
    private void cell(Canvas c, RectF a, float frac, int[] colors, float[] pos, String big, int bigColor, String inner, String label, String value) {
        boolean wide = a.width() > a.height() * 1.4f;
        float rad, cx, cy;
        if (wide) {
            rad = Math.min(a.height() * 0.39f, a.width() * 0.2f);
            float tw = Math.max(textWidth(label, unit * 0.9f, labelFace), value == null ? 0 : textWidth(value, unit * 1.3f, numFace));
            cx = a.centerX() - (rad * 2.5f + unit * 0.6f + tw) / 2 + rad * 1.25f;
            cy = a.centerY() + rad * 0.1f;
            float x = cx + rad * 1.25f + unit * 0.6f, w = a.right - x;
            text(c, label, x, value == null ? cy + unit * 0.3f : cy - unit * 0.4f, fit(label, unit * 0.9f, w, labelFace), DIM, labelFace, Paint.Align.LEFT, 0);
            if (value != null) text(c, value, x, cy + unit * 1.1f, fit(value, unit * 1.3f, w, numFace), TEXT, numFace, Paint.Align.LEFT, 0);
        } else {
            float cap = unit * (value == null ? 1.3f : 2.9f);
            rad = Math.min(a.width() * 0.34f, (a.height() - cap) / 2.25f);
            cx = a.centerX();
            cy = a.centerY() - (rad * 2.25f + cap) / 2 + rad * 1.25f;
            float y = cy + rad + unit * 0.9f;
            centered(c, label, cx, y, unit * 0.9f, a.width(), DIM, labelFace);
            if (value != null) centered(c, value, cx, y + unit * 1.5f, unit * 1.25f, a.width(), TEXT, numFace);
        }
        gauge(c, cx, cy, rad, rad * 0.14f, frac, colors, pos);
        text(c, big, cx, cy + rad * 0.2f, fit(big, rad * 0.62f, rad * 1.45f, numFace), bigColor, numFace, Paint.Align.CENTER, 0);
        if (inner != null) centered(c, inner, cx, cy + rad * 0.62f, unit * 0.72f, rad * 1.1f, FAINT, labelFace);
    }

    /** Splits the space under a tile header in two: side by side, or one above the other in a tall tile. */
    private RectF[] halves(RectF t, float top) {
        float pd = pad(t), l = t.left + pd, rr = t.right - pd, b = t.bottom - pd * 0.6f;
        if (t.height() > t.width())
            return new RectF[]{new RectF(l, top, rr, (top + b) / 2 - unit * 0.3f), new RectF(l, (top + b) / 2 + unit * 0.3f, rr, b)};
        float m = (l + rr) / 2;
        return new RectF[]{new RectF(l, top, m - pd / 2, b), new RectF(m + pd / 2, top, rr, b)};
    }

    private void drawFansTile(Canvas c, RectF t) {
        RectF[] a = halves(t, tile(c, t, L.t("ВЕНТИЛЯТОРЫ", "FANS"), null, GREEN));
        String[] key = {"fan1", "fan2"}, label = {L.t("процессор", "CPU"), L.t("видеокарта", "GPU")};
        for (int i = 0; i < 2; i++) {
            double raw = num(data, "pc", key[i]);
            if (raw < 0) raw = Double.NaN;
            float v = ease("tile" + key[i], raw);
            boolean none = Float.isNaN(v);
            cell(c, a[i], none ? Float.NaN : v / 5500f, TEMP_COLORS, TEMP_POS, none ? "—" : raw == 0 ? L.t("стоп", "off") : String.valueOf(Math.round(v / 10) * 10),
                    none ? DIM : raw >= 4200 ? YELLOW : TEXT, L.t("об/мин", "rpm"), label[i], null);
        }
    }

    private void drawPhoneTile(Canvas c, RectF t) {
        float top = tile(c, t, L.t("ТЕЛЕФОН", "PHONE"), phoneCharging ? L.t("заряжается", "charging") : L.t("от батареи", "on battery"), phoneCharging ? GREEN : YELLOW), pd = pad(t);
        RectF a = new RectF(t.left + pd, top, t.right - pd, t.bottom - pd * 0.6f);
        boolean known = phoneBattery >= 0;
        cell(c, a, known ? phoneBattery / 100f : Float.NaN, BAT_COLORS, BAT_POS, known ? phoneBattery + "%" : "—",
                known && phoneBattery < 20 ? RED : TEXT, L.t("заряд", "charge"), L.t("температура", "temperature"), Float.isNaN(phoneTemp) ? "—" : Math.round(phoneTemp) + "°");
    }

    private void drawFps(Canvas c, RectF t) {
        JSONObject f = data == null ? null : data.optJSONObject("fps");
        String app = f == null ? "" : f.optString("app", "");
        float top = tile(c, t, "FPS", null, GREEN);
        float pd = pad(t);
        float fv = ease("fps", f == null ? 0 : f.optDouble("value", 0));

        float recentMax = 0;
        for (int i = 0; i < histCount; i++) recentMax = Math.max(recentMax, fpsHist[i]);
        int scale = 60;
        for (int s : new int[]{60, 120, 144, 165, 240, 360}) { scale = s; if (s >= recentMax * 0.92f) break; }

        boolean tall = t.height() > t.width() * 0.9f;
        float areaH = t.height() * (tall ? 0.17f : 0.26f);
        RectF chart = new RectF(t.left, t.bottom - areaH, t.right, t.bottom);
        area(c, chart, t, fpsHist, scale, GREEN);

        float cx, cy, rad;
        if (tall) {
            rad = Math.min(t.width() * 0.31f, (chart.top - top) * 0.33f);
            cx = t.centerX();
            cy = top + rad * 1.3f;
        } else {
            rad = Math.min((t.bottom - top - areaH * 0.4f) * 0.40f, t.width() * 0.16f);
            cx = t.left + pd + rad * 1.35f;
            cy = top + (t.bottom - top - areaH * 0.3f) / 2;
        }
        float stroke = rad * 0.13f;
        gauge(c, cx, cy, rad, stroke, f == null ? Float.NaN : fv / scale, FPS_COLORS, FPS_POS);
        String big = f == null ? "—" : String.valueOf(Math.round(fv));
        int col = f == null ? FAINT : colorAt(Math.min(1, fv / scale), FPS_COLORS, FPS_POS);
        text(c, big, cx, cy + rad * 0.26f, rad * 0.78f, col, numFace, Paint.Align.CENTER, 0);
        text(c, L.t("из ", "of ") + scale, cx, cy + rad * 0.62f, unit * 0.8f, FAINT, labelFace, Paint.Align.CENTER, 0.08f);

        // app name and chips
        float ix, iy;
        Paint.Align al;
        if (tall) { ix = cx; iy = cy + rad + stroke * 2 + unit * 1.7f; al = Paint.Align.CENTER; }
        else { ix = cx + rad * 1.5f + pd; iy = cy - unit * 0.8f; al = Paint.Align.LEFT; }
        if (app.length() > 24) app = app.substring(0, 23) + "…";
        text(c, f == null ? L.t("нет активной игры", "no game running") : app, ix, iy, unit * 1.25f, f == null ? DIM : TEXT, labelFace, al, 0);
        if (f != null) {
            String low = f.isNull("low1") ? "—" : String.valueOf(f.optInt("low1"));
            int lowCol = f.isNull("low1") ? DIM : colorAt(Math.min(1, f.optInt("low1") / (float) scale), FPS_COLORS, FPS_POS);
            chip(c, ix, iy + unit * 2.0f, "1% LOW", low, lowCol, al);
        }
        JSONObject st = data == null ? null : data.optJSONObject("status");
        if (st != null && !"ok".equals(st.optString("fps")))
            text(c, "FPS: " + st.optString("fps"), ix, iy + unit * 4.0f, unit * 0.8f, YELLOW, labelFace, al, 0);
    }

    private void drawChip(Canvas c, RectF t, String title, String key, int accent, float[] hist) {
        float top = tile(c, t, title, str(data, key, "name"), accent);
        float pd = pad(t);
        double tempRaw = num(data, key, "temp");
        float temp = ease(key + "t", tempRaw), load = ease(key + "l", num(data, key, "load"));
        double clock = num(data, key, "clock"), power = num(data, key, "power");

        float areaH = t.height() * 0.22f;
        RectF chart = new RectF(t.left, t.bottom - areaH, t.right, t.bottom);
        area(c, chart, t, hist, 100, accent);

        float bodyB = chart.top + areaH * 0.35f;
        float rad = Math.min((bodyB - top) * 0.40f, t.width() * 0.17f);
        float stroke = rad * 0.15f;
        float cx = t.left + pd + rad + stroke * 1.6f, cy = top + (bodyB - top) / 2 + rad * 0.08f;
        gauge(c, cx, cy, rad, stroke, Float.isNaN(temp) ? Float.NaN : (temp - 30) / 70f, TEMP_COLORS, TEMP_POS);
        text(c, Float.isNaN(temp) ? "—" : Math.round(temp) + "°", cx + rad * 0.08f, cy + rad * 0.24f, rad * 0.68f,
                tempColor(tempRaw), numFace, Paint.Align.CENTER, 0);
        double hot = num(data, key, "hot");
        String under = "gpu".equals(key) && !Double.isNaN(hot) ? "hot " + Math.round(hot) + "°" : L.t("темп.", "temp");
        boolean wide = t.width() > t.height() * 2.6f;           // short wide tile: clock and power go to the right of the load
        if (!wide) text(c, under, cx, cy + rad * 0.62f, unit * 0.75f, FAINT, labelFace, Paint.Align.CENTER, 0.06f);
        JSONObject pcs = data == null ? null : data.optJSONObject("pc");
        int rpm = pcs == null ? -1 : pcs.optInt("gpu".equals(key) ? "fan2" : "fan1", -1);   // fan 1 cools the CPU, fan 2 the GPU
        if (rpm >= 0)
            text(c, rpm == 0 ? L.t("вент. стоп", "fans stopped") : L.t("вент. ", "fans ") + rpm, cx, cy + rad * 0.62f + unit * 1.05f, unit * 0.75f,
                    rpm >= 4200 ? YELLOW : DIM, labelFace, Paint.Align.CENTER, 0.04f);

        // right column: load, then clock and power
        float x0 = cx + rad + stroke * 2.2f + pd * 0.6f, x1 = t.right - pd;
        float colW = x1 - x0;
        float ls = unit * 0.72f;
        if (wide) colW = colW * 0.45f;
        float y = top + (bodyB - top) * (wide ? 0.24f : 0.20f);
        text(c, L.t("ЗАГРУЗКА", "LOAD"), x0, y, ls, DIM, labelFace, Paint.Align.LEFT, 0.12f);
        float big = Math.min(unit * 2.6f, (bodyB - top) * (wide ? 0.4f : 0.26f));
        y += big * 1.05f;
        String ld = Float.isNaN(load) ? "—" : String.valueOf(Math.round(load));
        text(c, ld, x0, y, big, TEXT, numFace, Paint.Align.LEFT, 0);
        if (!Float.isNaN(load))
            text(c, "%", x0 + textWidth(ld, big, numFace) + unit * 0.2f, y, big * 0.5f, DIM, numFace, Paint.Align.LEFT, 0);
        y += unit * 0.7f;
        bar(c, x0, y, colW, Math.max(5 * dp, unit * 0.32f), load / 100f, alpha(accent, 255), load > 90 ? RED : load > 60 ? YELLOW : GREEN);

        y += unit * 2.3f;
        if (wide) { x0 += colW + pd * 1.5f; colW = x1 - x0; y = top + (bodyB - top) * 0.24f; }
        String clk = Double.isNaN(clock) ? "—" : clock >= 1000
                ? String.format(Locale.US, "%.2f", clock / 1000) : String.format(Locale.US, "%.0f", clock);
        String clkU = Double.isNaN(clock) ? "" : clock >= 1000 ? L.t(" ГГц", " GHz") : L.t(" МГц", " MHz");
        String pw = Double.isNaN(power) ? "—" : String.format(Locale.US, "%.0f", power);
        stat(c, x0, y, L.t("ЧАСТОТА", "CLOCK"), clk, clkU);
        boolean column = t.height() > t.width();                // narrow tall tile: power goes below the clock
        stat(c, column ? x0 : x0 + colW * 0.55f, column ? y + unit * 2.9f : y, L.t("МОЩНОСТЬ", "POWER"), pw, Double.isNaN(power) ? "" : L.t(" Вт", " W"));
    }

    private void stat(Canvas c, float x, float y, String label, String value, String unitText) {
        float ls = unit * 0.68f, vs = unit * 1.35f;
        text(c, label, x, y, ls, FAINT, labelFace, Paint.Align.LEFT, 0.12f);
        text(c, value, x, y + vs * 1.15f, vs, TEXT, numFace, Paint.Align.LEFT, 0);
        text(c, unitText, x + textWidth(value, vs, numFace), y + vs * 1.15f, vs * 0.62f, DIM, labelFace, Paint.Align.LEFT, 0);
    }

    private void drawMem(Canvas c, RectF t) {
        float top = tile(c, t, L.t("ПАМЯТЬ", "MEMORY"), null, CYAN);
        float pd = pad(t);
        double used = num(data, "ram", "used"), avail = num(data, "ram", "avail");
        double vUsed = num(data, "gpu", "mem_used") / 1024, vTotal = num(data, "gpu", "mem_total") / 1024;
        if (t.width() < t.height() * 2.2f) {                     // tall or square tile: one ring above the other
            float rowH = (t.bottom - pd * 0.6f - top) / 2, rr = Math.min(rowH * 0.36f, t.width() * 0.16f);
            ring(c, t.left + pd, t.right - pd * 0.5f, top + rowH * 0.5f, rr, L.t("ОЗУ", "RAM"), used, used + avail, CYAN, "mr");
            ring(c, t.left + pd, t.right - pd * 0.5f, top + rowH * 1.5f, rr, L.t("ВИДЕОПАМЯТЬ", "VRAM"), vUsed, vTotal, PURPLE, "mv");
            return;
        }
        float half = (t.width() - pd * 3) / 2;
        float cy = top + (t.bottom - top) / 2;
        float rad = Math.min((t.bottom - top) * 0.32f, half * 0.16f);
        ring(c, t.left + pd, t.left + pd + half, cy, rad, L.t("ОЗУ", "RAM"), used, used + avail, CYAN, "mr");
        ring(c, t.left + pd * 2 + half, t.right - pd * 0.5f, cy, rad, L.t("ВИДЕОПАМЯТЬ", "VRAM"), vUsed, vTotal, PURPLE, "mv");
    }

    private void ring(Canvas c, float left, float right, float cy, float rad, String label, double used, double total, int color, String key) {
        float stroke = rad * 0.22f;
        float cx = left + rad + stroke;
        double fracRaw = total > 0 ? used / total : Double.NaN;
        float frac = ease(key, fracRaw);
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(stroke);
        p.setColor(TRACK);
        c.drawCircle(cx, cy, rad, p);
        if (!Float.isNaN(frac)) {
            int col = frac > 0.9f ? RED : frac > 0.75f ? YELLOW : color;
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(col);
            p.setShadowLayer(stroke * 0.8f, 0, 0, alpha(col, 150));
            c.drawArc(r, -90, 360 * Math.max(0.01f, frac), false, p);
            p.clearShadowLayer();
            p.setStrokeCap(Paint.Cap.BUTT);
        }
        text(c, Float.isNaN(frac) ? "—" : Math.round(frac * 100) + "%", cx, cy + rad * 0.2f, rad * 0.55f, TEXT, numFace, Paint.Align.CENTER, 0);

        float x = cx + rad + stroke + unit * 1.0f;
        float ls = unit * 0.72f, wide = textWidth(label, ls, labelFace) + 0.12f * ls * label.length();        // with the letter spacing
        text(c, label, x, cy - unit * 0.9f, Math.min(ls, ls * (right - x) / wide), DIM, labelFace, Paint.Align.LEFT, 0.12f);
        String v = Double.isNaN(used) ? "—" : String.format(Locale.US, "%.1f", used);
        float vs = unit * 1.6f;
        text(c, v, x, cy + vs * 0.55f, vs, TEXT, numFace, Paint.Align.LEFT, 0);
        String rest = Double.isNaN(total) ? "" : String.format(Locale.US, L.t(" / %.0f ГБ", " / %.0f GB"), total);
        text(c, rest, x + textWidth(v, vs, numFace), cy + vs * 0.55f, vs * 0.62f, DIM, labelFace, Paint.Align.LEFT, 0);
        if (!Double.isNaN(used) && !Double.isNaN(total))
            text(c, String.format(Locale.US, L.t("свободно %.1f ГБ", "%.1f GB free"), total - used), x, cy + vs * 0.55f + unit * 1.4f,
                    unit * 0.7f, FAINT, plainFace, Paint.Align.LEFT, 0.02f);
    }

    private void drawStrip(Canvas c, RectF t) {
        tile(c, t, null, null, 0);
        float s = Math.min(t.height() * 0.34f, unit * 1.2f);
        float cy = t.centerY();
        float x = t.left + 18 * dp;
        Date now = new Date();

        // Fn button on the right, everything else fills the space to its left
        float bh = Math.min(t.height() - 14 * dp, s * 2.6f);
        float fw = bh * 1.7f;
        fnButton.set(t.right - 10 * dp - fw, cy - bh / 2, t.right - 10 * dp, cy + bh / 2);
        float limit = fnButton.left - s;

        String time = clock.format(now);
        text(c, time, x, cy + s * 0.45f, s * 1.35f, TEXT, numFace, Paint.Align.LEFT, 0);
        x += textWidth(time, s * 1.35f, numFace) + s * 0.6f;
        if (!link.isEmpty() && !stale()) {           // connection badge: USB or Wi-Fi
            float bs = s * 0.62f, lw = textWidth(link, bs, numFace) + bs * 1.6f, bh2 = bs * 1.9f;
            int bc = "USB".equals(link) ? GREEN : CYAN;
            r.set(x, cy - bh2 / 2, x + lw, cy + bh2 / 2);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(bc, 40));
            c.drawRoundRect(r, bh2 / 2, bh2 / 2, p);
            text(c, link, x + lw / 2, cy + bs * 0.36f, bs, bc, numFace, Paint.Align.CENTER, 0.06f);
            x += lw + s * 0.6f;
        }
        String tt = timerText(timerInfo, timerAt);
        if (tt != null) {                              // sleep/shutdown timer badge
            float bs = s * 0.62f, lw = textWidth(tt, bs, numFace) + bs * 1.6f, bh2 = bs * 1.9f;
            r.set(x, cy - bh2 / 2, x + lw, cy + bh2 / 2);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(PURPLE, 50));
            c.drawRoundRect(r, bh2 / 2, bh2 / 2, p);
            text(c, tt, x + lw / 2, cy + bs * 0.36f, bs, PURPLE, numFace, Paint.Align.CENTER, 0.04f);
            x += lw + s * 0.6f;
        }
        String day = date.format(now);
        float dayW = textWidth(day, s * 0.75f, labelFace);
        float netW = s * 3.0f + 2 * textWidth(L.t("00.0 МБ/с", "00.0 MB/s"), s, numFace) + s * 3.0f;
        float tempW = Float.isNaN(phoneTemp) ? 0 : s * 6.5f;  // phone temperature has priority over the date
        if (x + dayW + s * 1.2f + netW + s * 9 + tempW < limit) {     // the date only when everything else still fits
            text(c, day, x, cy + s * 0.35f, s * 0.75f, DIM, labelFace, Paint.Align.LEFT, 0.02f);
            x += dayW + s * 1.2f;
        } else {
            x += s * 0.6f;
        }

        String down = speed(num(data, "net", "down")), up = speed(num(data, "net", "up"));
        float slot = textWidth(L.t("00.0 МБ/с", "00.0 MB/s"), s, numFace);
        if (x + s * 1.1f + s * 1.2f + slot < limit) {
            x = divider(c, x, t, s);
            x = arrow(c, x, cy, s, true, CYAN);
            text(c, down, x, cy + s * 0.38f, s, TEXT, numFace, Paint.Align.LEFT, 0);
            x += slot + s * 0.9f;
        }
        if (x + s * 1.2f + slot < limit) {
            x = arrow(c, x, cy, s, false, PURPLE);
            text(c, up, x, cy + s * 0.38f, s, TEXT, numFace, Paint.Align.LEFT, 0);
            x += slot + s * 1.0f;
        }

        double bat = num(data, "bat", "level");
        if (!Double.isNaN(bat) && x + s * 9 + tempW < limit) {
            x = divider(c, x, t, s);
            battery(c, x, cy, s, (float) bat);
            String bt = Math.round(bat) + "%";
            text(c, bt, x + s * 1.9f, cy + s * 0.38f, s, bat < 20 ? RED : TEXT, numFace, Paint.Align.LEFT, 0);
            text(c, L.t("ноутбук", "laptop"), x + s * 1.9f + textWidth(bt, s, numFace) + s * 0.4f, cy + s * 0.3f,
                    s * 0.7f, FAINT, labelFace, Paint.Align.LEFT, 0.02f);
            x += s * 1.9f + textWidth(bt, s, numFace) + s * 0.4f + textWidth(L.t("ноутбук", "laptop"), s * 0.7f, labelFace) + s * 0.9f;
        }
        if (!Float.isNaN(phoneTemp) && x + s * 5 < limit) {     // phone battery temperature
            boolean hot = phoneTemp >= PHONE_HOT;
            x = divider(c, x, t, s);
            String pt = Math.round(phoneTemp) + "°";
            text(c, pt, x, cy + s * 0.38f, s, hot ? RED : phoneTemp >= 37 ? YELLOW : TEXT, numFace, Paint.Align.LEFT, 0);
            text(c, L.t("телефон", "phone"), x + textWidth(pt, s, numFace) + s * 0.4f, cy + s * 0.3f, s * 0.7f, FAINT, labelFace, Paint.Align.LEFT, 0.02f);
        }
        drawFnButton(c, s);
        if (!Float.isNaN(phoneTemp) && phoneTemp >= PHONE_HOT) {    // hard-to-miss warning on top
            String msg = L.t("Телефон греется: ", "Phone is hot: ") + Math.round(phoneTemp) + L.t("°  ·  сними с зарядки или убери от ПК", "°  ·  unplug it or move it away from the PC");
            float mw = textWidth(msg, s * 0.9f, labelFace) + s * 3, mh = s * 2.4f, mx = getWidth() / 2f;
            r.set(mx - mw / 2, 6 * dp, mx + mw / 2, 6 * dp + mh);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            boolean blink = (SystemClock.uptimeMillis() / 700) % 2 == 0;
            p.setColor(alpha(RED, blink ? 230 : 170));
            c.drawRoundRect(r, mh / 2, mh / 2, p);
            text(c, msg, mx, r.centerY() + s * 0.32f, s * 0.9f, Color.WHITE, labelFace, Paint.Align.CENTER, 0.01f);
            postInvalidateDelayed(350);
        }
    }

    private void drawFnButton(Canvas c, float s) {
        float bh = fnButton.height();
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(22, 255, 255, 255));
        c.drawRoundRect(fnButton, bh / 2, bh / 2, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * dp);
        p.setColor(alpha(PURPLE, 150));
        c.drawRoundRect(fnButton, bh / 2, bh / 2, p);
        text(c, "Fn", fnButton.centerX(), fnButton.centerY() + s * 0.38f, s * 1.05f, TEXT, numFace, Paint.Align.CENTER, 0.04f);
    }

    // ---------- night clock with animated weather ----------
    private WeatherScene scene;
    private JSONObject weather;
    private String weatherNote;
    private int demo = -1;
    private long demoUntil, previewUntil, tapDownAt;

    void setWeather(JSONObject wx, String note) { weather = wx; weatherNote = note; invalidate(); }
    void preview(long ms) { previewUntil = SystemClock.elapsedRealtime() + ms; invalidate(); }

    static String describe(int code) {
        switch (code) {
            case 0: return L.t("Ясно", "Clear");
            case 1: return L.t("Преимущественно ясно", "Mostly clear");
            case 2: return L.t("Переменная облачность", "Partly cloudy");
            case 3: return L.t("Пасмурно", "Overcast");
            case 45: return L.t("Туман", "Fog");
            case 48: return L.t("Туман с изморозью", "Freezing fog");
            case 51: return L.t("Лёгкая морось", "Light drizzle");
            case 53: return L.t("Морось", "Drizzle");
            case 55: return L.t("Сильная морось", "Heavy drizzle");
            case 56: case 57: return L.t("Ледяная морось", "Freezing drizzle");
            case 61: return L.t("Небольшой дождь", "Light rain");
            case 63: return L.t("Дождь", "Rain");
            case 65: return L.t("Сильный дождь", "Heavy rain");
            case 66: case 67: return L.t("Ледяной дождь", "Freezing rain");
            case 71: return L.t("Небольшой снег", "Light snow");
            case 73: return L.t("Снег", "Snow");
            case 75: return L.t("Сильный снег", "Heavy snow");
            case 77: return L.t("Снежная крупа", "Snow grains");
            case 80: return L.t("Небольшой ливень", "Light showers");
            case 81: return L.t("Ливень", "Showers");
            case 82: return L.t("Сильный ливень", "Heavy showers");
            case 85: return L.t("Снегопад", "Snow showers");
            case 86: return L.t("Сильный снегопад", "Heavy snow showers");
            case 95: return L.t("Гроза", "Thunderstorm");
            case 96: case 99: return L.t("Гроза с градом", "Thunderstorm with hail");
            default: return "";
        }
    }

    private static String deg(double t) {
        long v = Math.round(t);
        return (v < 0 ? "−" + (-v) : String.valueOf(v)) + "°";
    }

    private void drawClock(Canvas c, float w, float h) {
        long nowMs = System.currentTimeMillis();
        Date now = new Date(nowMs);
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        boolean day = weather != null ? weather.optBoolean("day", hour >= 7 && hour < 19) : hour >= 7 && hour < 19;
        int type = weather != null ? WeatherScene.typeFor(weather.optInt("code", 0)) : WeatherScene.CLEAR;
        float wind = weather != null ? (float) weather.optDouble("wind", 5) : 5;
        boolean demoOn = demo >= 0 && SystemClock.elapsedRealtime() < demoUntil;
        if (demoOn) { type = demo; wind = 15; } else demo = -1;
        if (scene == null) scene = new WeatherScene(dp);
        scene.draw(c, (int) w, (int) h, type, day, wind, WeatherScene.moonPhase(nowMs));

        // drift a little every minute so nothing stays lit in one place for hours
        long minute = nowMs / 60000;
        float dx = ((minute % 7) - 3) * 6 * dp, dy = ((minute % 5) - 2) * 5 * dp;
        boolean land = w > h;
        int timeCol = Color.rgb(175, 188, 210), sub = Color.rgb(125, 135, 156), faint = Color.rgb(98, 108, 126);
        String d = dateLong.format(now);
        d = d.substring(0, 1).toUpperCase(L.LOCALE) + d.substring(1);
        String st = L.t("ПК не в сети", "PC offline");
        if (phoneBattery >= 0) st += L.t("   ·   телефон ", "   ·   phone ") + phoneBattery + "%" + (phoneCharging ? " ⚡" : "")
                + (Float.isNaN(phoneTemp) ? "" : "  " + Math.round(phoneTemp) + "°");
        boolean hot = !Float.isNaN(phoneTemp) && phoneTemp >= PHONE_HOT;
        if (hot) st = L.t("телефон греется: ", "phone is hot: ") + Math.round(phoneTemp) + L.t("° — сними с зарядки или убери от ПК", "° — unplug it or move it away from the PC");

        float big, cx, cy, wx, wy;
        if (land) {
            big = Math.min(w * 0.2f, h * 0.36f);
            cx = w * 0.36f + dx; cy = h * 0.5f + dy;
            wx = w * 0.76f + dx; wy = h * 0.42f + dy;
        } else {
            big = Math.min(w * 0.3f, h * 0.16f);
            cx = w / 2 + dx; cy = h * 0.36f + dy;
            wx = w / 2 + dx; wy = h * 0.66f + dy;
        }
        text(c, clock.format(now), cx, cy + big * 0.12f, big, timeCol, thinFace, Paint.Align.CENTER, 0.02f);
        text(c, d, cx, cy + big * 0.12f + unit * 2.6f, unit * 1.45f, sub, labelFace, Paint.Align.CENTER, 0.02f);
        text(c, st, cx, cy + big * 0.12f + unit * 4.7f, unit * 0.95f, faint, labelFace, Paint.Align.CENTER, 0.04f);

        if (weather != null) {
            float tb = big * 0.62f;
            text(c, deg(weather.optDouble("temp")), wx, wy, tb, timeCol, thinFace, Paint.Align.CENTER, 0);
            float y = wy + unit * 2.3f;
            text(c, describe(weather.optInt("code")), wx, y, unit * 1.3f, sub, labelFace, Paint.Align.CENTER, 0.01f);
            y += unit * 1.9f;
            text(c, L.t("ощущается ", "feels like ") + deg(weather.optDouble("feels")) + L.t("   ·   ветер ", "   ·   wind ") + Math.round(weather.optDouble("wind") / 3.6) + L.t(" м/с", " m/s"),
                    wx, y, unit * 0.95f, faint, labelFace, Paint.Align.CENTER, 0.02f);
            y += unit * 1.6f;
            text(c, L.t("сегодня ", "today ") + deg(weather.optDouble("tmin")) + " … " + deg(weather.optDouble("tmax")), wx, y, unit * 0.95f, faint,
                    labelFace, Paint.Align.CENTER, 0.02f);
            y += unit * 1.6f;
            String tm = describe(weather.optInt("t2code"));
            text(c, L.t("завтра ", "tomorrow ") + deg(weather.optDouble("t2min")) + " … " + deg(weather.optDouble("t2max")) + (tm.isEmpty() ? "" : ", " + tm.toLowerCase(L.LOCALE)),
                    wx, y, unit * 0.95f, faint, labelFace, Paint.Align.CENTER, 0.02f);
            y += unit * 1.6f;
            text(c, weather.optString("city"), wx, y, unit * 0.85f, Color.rgb(80, 88, 106), labelFace, Paint.Align.CENTER, 0.08f);
        } else {
            text(c, weatherNote != null ? weatherNote : L.t("Погода: зажми экран → «Город для погоды»", "Weather: long-press the screen → \"Weather city\""), wx, wy, unit * 1.0f, faint,
                    labelFace, Paint.Align.CENTER, 0.02f);
        }
        if (demoOn) text(c, L.t("демо: ", "demo: ") + WeatherScene.DEMO_NAMES[demo] + L.t("  ·  касание — следующая", "  ·  tap for the next one"), w / 2, unit * 2.2f,
                unit * 0.9f, sub, labelFace, Paint.Align.CENTER, 0.04f);
        postInvalidateDelayed(33);
    }

    private float divider(Canvas c, float x, RectF t, float s) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(BORDER);
        c.drawRect(x, t.top + t.height() * 0.28f, x + 1 * dp, t.bottom - t.height() * 0.28f, p);
        return x + s * 1.1f;
    }

    private float arrow(Canvas c, float x, float cy, float s, boolean down, int color) {
        float w = s * 0.75f, h = s * 0.8f;
        Path a = new Path();
        if (down) { a.moveTo(x, cy - h * 0.15f); a.lineTo(x + w, cy - h * 0.15f); a.lineTo(x + w / 2, cy + h * 0.5f); }
        else { a.moveTo(x, cy + h * 0.25f); a.lineTo(x + w, cy + h * 0.25f); a.lineTo(x + w / 2, cy - h * 0.45f); }
        a.close();
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        p.setShadowLayer(4 * dp, 0, 0, alpha(color, 160));
        c.drawPath(a, p);
        p.clearShadowLayer();
        return x + w + s * 0.45f;
    }

    private void battery(Canvas c, float x, float cy, float s, float level) {
        float w = s * 1.45f, h = s * 0.8f;
        r.set(x, cy - h / 2, x + w, cy + h / 2);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * dp);
        p.setColor(DIM);
        c.drawRoundRect(r, h * 0.2f, h * 0.2f, p);
        p.setStyle(Paint.Style.FILL);
        c.drawRect(x + w + 1 * dp, cy - h * 0.2f, x + w + 1 * dp + h * 0.15f, cy + h * 0.2f, p);
        float in = 3 * dp;
        p.setColor(level < 20 ? RED : level < 40 ? YELLOW : GREEN);
        r.set(x + in, cy - h / 2 + in, x + in + (w - 2 * in) * Math.max(0.05f, level / 100f), cy + h / 2 - in);
        c.drawRoundRect(r, h * 0.1f, h * 0.1f, p);
    }

    private void drawOffline(Canvas c, float w, float h) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(215, 5, 7, 11));
        c.drawRect(0, 0, w, h, p);
        float s = Math.min(w, h) * 0.065f;
        float phase = (SystemClock.elapsedRealtime() % 1600) / 1600f;   // pulsing dot
        float pr = s * (0.25f + 0.15f * (float) Math.sin(phase * Math.PI * 2));
        p.setColor(YELLOW);
        p.setShadowLayer(s * 0.5f, 0, 0, alpha(YELLOW, 200));
        c.drawCircle(w / 2, h / 2 - s * 1.9f, pr, p);
        p.clearShadowLayer();
        text(c, L.t("Нет связи с ПК", "No connection to the PC"), w / 2, h / 2 - s * 0.2f, s, TEXT, numFace, Paint.Align.CENTER, 0);
        text(c, L.t("Подключи телефон к той же сети Wi‑Fi, что и ПК, или кабелем USB", "Put the phone on the same Wi‑Fi as the PC, or plug in a USB cable"), w / 2, h / 2 + s * 0.9f, s * 0.48f, DIM, labelFace, Paint.Align.CENTER, 0);
        text(c, L.t("долгое нажатие — меню", "long-press for the menu"), w / 2, h / 2 + s * 1.7f, s * 0.4f, FAINT, labelFace, Paint.Align.CENTER, 0.06f);
        animating = true;
    }
}

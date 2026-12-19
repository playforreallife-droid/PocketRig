package app.pocketrig;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** Touchpad page: pad with gestures, left/right buttons, a row of special keys and the keyboard toggle. */
public class TouchpadView extends View {
    interface Listener {
        void onBack();
        void onKeyboard();
        void onScreen();
    }

    private static final int BG_TOP = Color.rgb(13, 17, 26), BG_BOTTOM = Color.rgb(5, 7, 11);
    private static final int TILE_TOP = Color.rgb(24, 29, 41), TILE_BOTTOM = Color.rgb(15, 19, 27);
    private static final int BORDER = Color.argb(26, 255, 255, 255);
    private static final int TEXT = Color.rgb(240, 243, 248), DIM = Color.rgb(128, 138, 156), FAINT = Color.rgb(70, 78, 94);
    private static final int GREEN = Color.rgb(34, 227, 160), YELLOW = Color.rgb(255, 197, 61);
    private static final int BLUE = Color.rgb(79, 140, 255), PURPLE = Color.rgb(168, 121, 255);

    private static final class Key {
        final String id, label; final RectF r = new RectF();
        Key(String id, String label) { this.id = id; this.label = label; }
    }

    private final Key[] keys = {
            new Key("esc", "Esc"), new Key("tab", "Tab"), new Key("win", "Win"), new Key("alttab", "Alt+Tab"),
            new Key("left", "←"), new Key("up", "↑"), new Key("down", "↓"), new Key("right", "→"),
            new Key("back", "⌫"), new Key("enter", "Enter"), new Key("kbd", "⌨"), new Key("screen", L.t("Экран ›", "Screen ›")),
    };

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF backR = new RectF(), pad = new RectF(), lBtn = new RectF(), rBtn = new RectF();
    private final float dp;
    private final Typeface labelFace = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private InputLink link;
    private Listener listener;
    private boolean keyboardShown;

    // pointer id -> role: "pad", "l", "r", key id, "backbtn"
    private final SparseArray<String> roles = new SparseArray<>();
    private final SparseArray<float[]> last = new SparseArray<>();
    private final SparseArray<float[]> origin = new SparseArray<>();
    private String pressedKey;
    private boolean lHeld, rHeld;

    // pad gesture state
    private int padCount, maxPad;
    private long padDownAt, lastTapAt;
    private float padMoved, lastTapX, lastTapY, downX, downY;
    private boolean dragArmed, dragging;
    private final List<float[]> ripples = new ArrayList<>();   // x, y, start time

    public TouchpadView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
    }

    void setLink(InputLink l) { link = l; }
    void setListener(Listener l) { listener = l; }
    void setKeyboardShown(boolean s) { keyboardShown = s; invalidate(); }

    // ---------- touch ----------
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        int idx = e.getActionIndex();
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int id = e.getPointerId(idx);
                float x = e.getX(idx), y = e.getY(idx);
                String role = roleAt(x, y);
                roles.put(id, role);
                last.put(id, new float[]{x, y});
                origin.put(id, new float[]{x, y});
                if ("pad".equals(role)) padDown(x, y);
                else if ("l".equals(role)) { lHeld = true; send("l", "d"); haptic(); }
                else if ("r".equals(role)) { rHeld = true; send("r", "d"); haptic(); }
                else if (role != null) { pressedKey = role; haptic(); }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float sx = 0, sy = 0;
                int n = 0;
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i);
                    if (!"pad".equals(roles.get(id))) continue;
                    float[] l = last.get(id);
                    float x = e.getX(i), y = e.getY(i);
                    if (l == null) continue;
                    sx += x - l[0]; sy += y - l[1];
                    l[0] = x; l[1] = y;
                    n++;
                }
                if (n > 0) padMove(sx / n, sy / n, n);
                if (pressedKey != null) {
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        float[] o = origin.get(e.getPointerId(i));
                        if (o != null && pressedKey.equals(roles.get(e.getPointerId(i))) && Math.abs(e.getX(i) - o[0]) > 24 * dp) {
                            pressedKey = null;
                            invalidate();
                        }
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                int id = e.getPointerId(idx);
                String role = roles.get(id);
                float x = e.getX(idx), y = e.getY(idx);
                float[] o = origin.get(id);
                roles.remove(id);
                last.remove(id);
                origin.remove(id);
                // swipe right from the left edge or along the key row: back to the Fn page
                if (o != null && act != MotionEvent.ACTION_CANCEL && role != null && !"pad".equals(role) && !"l".equals(role) && !"r".equals(role)
                        && x - o[0] > getWidth() * 0.15f && Math.abs(y - o[1]) < (x - o[0]) * 0.6f) {
                    pressedKey = null;
                    roles.clear(); last.clear(); origin.clear();
                    if (listener != null) listener.onBack();
                    invalidate();
                    return true;
                }
                if ("pad".equals(role)) padUp(x, y, act == MotionEvent.ACTION_CANCEL);
                else if ("l".equals(role)) { lHeld = false; send("l", "u"); }
                else if ("r".equals(role)) { rHeld = false; send("r", "u"); }
                else if (role != null && role.equals(pressedKey)) {
                    pressedKey = null;
                    if (act != MotionEvent.ACTION_CANCEL && roleAt(x, y) != null && roleAt(x, y).equals(role)) keyTap(role);
                }
                if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) { roles.clear(); last.clear(); origin.clear(); pressedKey = null; }
                invalidate();
                return true;
            }
        }
        return true;
    }

    private void haptic() { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); }

    private String roleAt(float x, float y) {
        if (backR.contains(x, y)) return "backbtn";
        if (y >= pad.top && x < 26 * dp) return "edge";              // left edge strip: page swipe, not the pad
        for (Key k : keys) if (k.r.contains(x, y)) return k.id;
        if (lBtn.contains(x, y)) return "l";
        if (rBtn.contains(x, y)) return "r";
        if (pad.contains(x, y)) return "pad";
        return null;
    }

    private void keyTap(String id) {
        if ("edge".equals(id)) return;
        if ("backbtn".equals(id)) { if (listener != null) listener.onBack(); return; }
        if ("kbd".equals(id)) { if (listener != null) listener.onKeyboard(); return; }
        if ("screen".equals(id)) { if (listener != null) listener.onScreen(); return; }
        if (link != null) link.key(id);
    }

    private void send(String b, String what) { if (link != null) link.button(b, what); }

    private void padDown(float x, float y) {
        padCount++;
        if (padCount == 1) {
            long now = SystemClock.uptimeMillis();
            padDownAt = now;
            padMoved = 0;
            maxPad = 1;
            downX = x; downY = y;
            dragArmed = now - lastTapAt < 260 && Math.hypot(x - lastTapX, y - lastTapY) < 60 * dp;
            dragging = false;
        } else {
            maxPad = Math.max(maxPad, padCount);
        }
    }

    private void padMove(float dx, float dy, int fingers) {
        padMoved += Math.hypot(dx, dy);
        if (link == null) return;
        if (maxPad >= 2) {
            if (fingers >= 2) link.scroll(-dx * 2.2f, dy * 2.2f);     // content follows the fingers
            return;                                                    // after a 2-finger gesture: no cursor jumps
        }
        if (dragArmed && !dragging && padMoved > 8 * dp) {
            dragging = true;
            send("l", "d");
        }
        // gentle acceleration: slow moves are precise, fast moves cross the screen
        float dist = (float) Math.hypot(dx, dy) / dp;
        float gain = 0.75f + Math.min(1.8f, dist * 0.09f);
        link.move(dx * gain, dy * gain);
    }

    private void padUp(float x, float y, boolean cancel) {
        padCount = Math.max(0, padCount - 1);
        if (padCount > 0) return;
        long dur = SystemClock.uptimeMillis() - padDownAt;
        if (dragging) {
            send("l", "u");
            dragging = false;
        } else if (!cancel && maxPad == 1 && dur < 220 && padMoved < 10 * dp) {
            send("l", "c");
            lastTapAt = SystemClock.uptimeMillis();
            lastTapX = x; lastTapY = y;
            ripples.add(new float[]{x, y, SystemClock.uptimeMillis(), 0});
            haptic();
        } else if (!cancel && maxPad == 2 && dur < 320 && padMoved < 20 * dp) {
            send("r", "c");
            ripples.add(new float[]{downX, downY, SystemClock.uptimeMillis(), 1});
            haptic();
        }
        dragArmed = false;
        maxPad = 0;
        invalidate();
    }

    // ---------- drawing ----------
    private void text(Canvas c, String s, float x, float y, float size, int color, Paint.Align a) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(size);
        p.setColor(color);
        p.setTypeface(labelFace);
        p.setTextAlign(a);
        c.drawText(s, x, y, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private static int alpha(int color, int a) { return (color & 0x00FFFFFF) | (a << 24); }

    private void pill(Canvas c, RectF r, String label, float ts, boolean down, int accent, boolean filled) {
        float rad = r.height() / 2;
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(down ? alpha(accent, 90) : filled ? alpha(accent, 55) : Color.argb(20, 255, 255, 255));
        c.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(down || filled ? alpha(accent, 170) : BORDER);
        c.drawRoundRect(r, rad, rad, p);
        text(c, label, r.centerX(), r.centerY() + ts * 0.36f, ts, TEXT, Paint.Align.CENTER);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float unit = Math.min(w, h) * 0.034f;
        p.setShader(new LinearGradient(0, 0, w * 0.3f, h, BG_TOP, BG_BOTTOM, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);

        float g = 10 * dp;
        float ts = unit * 1.0f;
        float kh = Math.max(40 * dp, unit * 2.6f);
        // top rows: back pill + keys, wrapping when the screen is narrow
        p.setTextSize(ts);
        p.setTypeface(labelFace);
        float x = g, y = g;
        backR.set(x, y, x + p.measureText("‹  Fn") + ts * 2.2f, y + kh);
        x = backR.right + g;
        for (Key k : keys) {
            float kw = Math.max(kh * 1.15f, p.measureText(k.label) + ts * 2.2f);
            if (x + kw > w - g) { x = g; y += kh + g * 0.8f; }
            k.r.set(x, y, x + kw, y + kh);
            x += kw + g * 0.8f;
        }
        float top = y + kh + g;

        // bottom: mouse buttons
        float bh = Math.max(56 * dp, h * 0.14f);
        float bTop = h - g - bh;
        float half = (w - g * 3) / 2;
        lBtn.set(g, bTop, g + half, bTop + bh);
        rBtn.set(g * 2 + half, bTop, w - g, bTop + bh);
        pad.set(g, top, w - g, bTop - g);

        // pad
        float rad = 22 * dp;
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, pad.top, 0, pad.bottom, TILE_TOP, TILE_BOTTOM, Shader.TileMode.CLAMP));
        c.drawRoundRect(pad, rad, rad, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(padCount > 0 ? alpha(BLUE, 120) : BORDER);
        c.drawRoundRect(pad, rad, rad, p);
        // dot grid
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(16, 255, 255, 255));
        float step = 28 * dp;
        for (float gx = pad.left + step; gx < pad.right - step / 2; gx += step)
            for (float gy = pad.top + step; gy < pad.bottom - step / 2; gy += step)
                c.drawCircle(gx, gy, 1.3f * dp, p);
        boolean ok = link != null && link.connected();
        if (padCount == 0) {
            float cy = pad.centerY();
            text(c, ok ? L.t("Тачпад", "Touchpad") : L.t("Нет связи с ПК", "No connection to the PC"), pad.centerX(), cy - unit * 0.4f, unit * 1.5f,
                    ok ? Color.argb(70, 255, 255, 255) : YELLOW, Paint.Align.CENTER);
            text(c, L.t("касание — клик   ·   два пальца — прокрутка, касание двумя — правый клик   ·   двойное касание и веди — перетащить", "tap — click   ·   two fingers — scroll, two-finger tap — right click   ·   double-tap and move — drag"),
                    pad.centerX(), cy + unit * 1.4f, unit * 0.8f, FAINT, Paint.Align.CENTER);
        }
        // tap ripples
        long now = SystemClock.uptimeMillis();
        boolean anim = false;
        for (int i = ripples.size() - 1; i >= 0; i--) {
            float[] r = ripples.get(i);
            float t = (now - r[2]) / 350f;
            if (t >= 1) { ripples.remove(i); continue; }
            anim = true;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * dp);
            p.setColor(alpha(r[3] == 1 ? PURPLE : BLUE, (int) (200 * (1 - t))));
            c.drawCircle(r[0], r[1], (14 + 40 * t) * dp, p);
        }
        // status dot
        p.setStyle(Paint.Style.FILL);
        p.setColor(ok ? GREEN : YELLOW);
        c.drawCircle(pad.right - 16 * dp, pad.top + 16 * dp, 4.5f * dp, p);

        // buttons and keys
        pill(c, backR, "‹  Fn", ts, "backbtn".equals(pressedKey), BLUE, false);
        for (Key k : keys)
            pill(c, k.r, k.label, ts, k.id.equals(pressedKey), "kbd".equals(k.id) ? PURPLE : BLUE,
                    "kbd".equals(k.id) && keyboardShown);
        mouseBtn(c, lBtn, L.t("ЛКМ", "Left"), lHeld || dragging, unit);
        mouseBtn(c, rBtn, L.t("ПКМ", "Right"), rHeld, unit);
        if (anim) postInvalidateOnAnimation();
    }

    private void mouseBtn(Canvas c, RectF r, String label, boolean down, float unit) {
        float rad = 18 * dp;
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, r.top, 0, r.bottom, down ? alpha(BLUE, 90) : TILE_TOP,
                down ? alpha(BLUE, 40) : TILE_BOTTOM, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(down ? alpha(BLUE, 170) : BORDER);
        c.drawRoundRect(r, rad, rad, p);
        text(c, label, r.centerX(), r.centerY() + unit * 0.45f, unit * 1.2f, down ? TEXT : DIM, Paint.Align.CENTER);
    }
}

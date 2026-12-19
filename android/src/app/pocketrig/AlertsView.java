package app.pocketrig;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Serious problems on both laptops: what is wrong right now (heat, full memory) and Windows events of 14 days. */
public class AlertsView extends View {
    private static final int BG_TOP = Color.rgb(13, 17, 26), BG_BOTTOM = Color.rgb(5, 7, 11);
    private static final int TILE_TOP = Color.rgb(24, 29, 41), TILE_BOTTOM = Color.rgb(15, 19, 27);
    private static final int BORDER = Color.argb(26, 255, 255, 255);
    private static final int TEXT = Color.rgb(240, 243, 248), DIM = Color.rgb(128, 138, 156), FAINT = Color.rgb(78, 87, 104);
    private static final int GREEN = Color.rgb(34, 227, 160), YELLOW = Color.rgb(255, 197, 61), RED = Color.rgb(255, 90, 95);
    private static final int ORANGE = Color.rgb(255, 140, 66), CYAN = Color.rgb(56, 189, 248), PURPLE = Color.rgb(168, 121, 255);

    /** One line on the page. */
    static final class Item {
        final long t; final String sev, text; final boolean now;
        Item(long t, String sev, String text, boolean now) { this.t = t; this.sev = sev; this.text = text; this.now = now; }
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface numFace = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final Typeface labelFace = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final float dp;
    private float unit;
    private float downX, downY;
    private Runnable onBack;

    private JSONObject myStats;
    private JSONArray myEvents;
    private boolean myOnline;

    public AlertsView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        setLongClickable(true);
    }

    void setOnBack(Runnable r) { onBack = r; }

    void setMine(JSONObject stats, boolean online) { myStats = stats; myOnline = online; invalidate(); }
    void setMyEvents(JSONArray a) { if (a != null) myEvents = a; invalidate(); }

    /** Problems happening right now, judged from the live sensors. */
    static List<Item> current(JSONObject d) {
        List<Item> out = new ArrayList<>();
        if (d == null) return out;
        double ct = num(d, "cpu", "temp"), gt = num(d, "gpu", "temp");
        if (ct >= 95) out.add(new Item(0, "crit", String.format(Locale.US, L.t("Процессор перегрет: %.0f°", "CPU overheating: %.0f°"), ct), true));
        else if (ct >= 90) out.add(new Item(0, "warn", String.format(Locale.US, L.t("Процессор горячий: %.0f°", "CPU is hot: %.0f°"), ct), true));
        if (gt >= 87) out.add(new Item(0, "crit", String.format(Locale.US, L.t("Видеокарта перегрета: %.0f°", "GPU overheating: %.0f°"), gt), true));
        double vu = num(d, "gpu", "mem_used"), vt = num(d, "gpu", "mem_total");
        if (vt > 0 && vu / vt >= 0.95) out.add(new Item(0, "err", String.format(Locale.US, L.t("Видеопамять заполнена: %.1f из %.0f ГБ", "VRAM is full: %.1f of %.0f GB"), vu / 1024, vt / 1024), true));
        double rl = num(d, "ram", "load");
        if (rl >= 92) out.add(new Item(0, "warn", String.format(Locale.US, L.t("Оперативка почти занята: %.0f%%", "RAM almost full: %.0f%%"), rl), true));
        JSONObject disk = d.optJSONObject("disk");
        if (disk != null && !disk.isNull("free") && disk.optDouble("free", 999) < 10)
            out.add(new Item(0, "err", String.format(Locale.US, L.t("На диске C: осталось %.1f ГБ", "Drive C: only %.1f GB left"), disk.optDouble("free")), true));
        JSONObject bat = d.optJSONObject("bat");
        double lvl = num(d, "bat", "level");
        if (bat != null && bat.has("plugged") && !bat.optBoolean("plugged", true) && lvl < 15)
            out.add(new Item(0, "warn", String.format(Locale.US, L.t("Батарея садится: %.0f%%", "Battery low: %.0f%%"), lvl), true));
        return out;
    }

    static List<Item> events(JSONArray a) {
        List<Item> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null) out.add(new Item(o.optLong("t") * 1000, o.optString("sev", "warn"), (L.RU ? o.optString("text", "") : o.optString("text_en", o.optString("text", ""))), false));
        }
        return out;
    }

    /** How many serious (not just "a program crashed") events are newer than `since`, plus live critical alerts. */
    static int serious(JSONArray a, JSONObject live, long since) {
        int n = 0;
        for (Item it : events(a)) if (!"warn".equals(it.sev) && it.t > since) n++;
        for (Item it : current(live)) if ("crit".equals(it.sev)) n++;
        return n;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { downX = e.getX(); downY = e.getY(); }
        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            if (-dy > getHeight() * 0.15f && Math.abs(dx) < Math.abs(dy) * 0.7f && onBack != null) {   // swipe up: back
                cancelLongPress();
                onBack.run();
                return true;
            }
        }
        return super.onTouchEvent(e);
    }

    // ---------- helpers ----------
    private static double num(JSONObject d, String group, String key) {
        JSONObject g = d == null ? null : d.optJSONObject(group);
        if (g == null || g.isNull(key)) return Double.NaN;
        return g.optDouble(key, Double.NaN);
    }

    private static int sevColor(String sev) { return "crit".equals(sev) ? RED : "err".equals(sev) ? ORANGE : YELLOW; }

    private static String when(long t) {
        Calendar now = Calendar.getInstance(), then = Calendar.getInstance();
        then.setTimeInMillis(t);
        String hm = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(t));
        int days = now.get(Calendar.DAY_OF_YEAR) - then.get(Calendar.DAY_OF_YEAR) + 365 * (now.get(Calendar.YEAR) - then.get(Calendar.YEAR));
        if (days == 0) return L.t("сегодня ", "today ") + hm;
        if (days == 1) return L.t("вчера ", "yesterday ") + hm;
        return new SimpleDateFormat("d MMM", L.LOCALE).format(new Date(t)) + " " + hm;
    }

    private void text(Canvas c, String s, float x, float y, float size, int color, Typeface face, Paint.Align a) {
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setTextSize(size);
        p.setColor(color);
        p.setTypeface(face);
        p.setTextAlign(a);
        c.drawText(s, x, y, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private String fit(String s, float size, Typeface face, float maxW) {
        p.setTextSize(size);
        p.setTypeface(face);
        if (p.measureText(s) <= maxW) return s;
        while (s.length() > 2 && p.measureText(s + "…") > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    // ---------- drawing ----------
    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        unit = Math.min(w, h) * 0.034f;
        p.setShader(new LinearGradient(0, 0, w * 0.3f, h, BG_TOP, BG_BOTTOM, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);

        float g = 10 * dp, headH = Math.max(40 * dp, h * 0.1f);
        float hy = g + headH * 0.62f;
        text(c, L.t("ОШИБКИ И ПРЕДУПРЕЖДЕНИЯ", "ERRORS AND WARNINGS"), g * 1.6f, hy, unit * 1.2f, TEXT, numFace, Paint.Align.LEFT);
        text(c, L.t("за 14 дней · свайп вверх — назад", "last 14 days · swipe up to go back"), w - g * 1.6f, hy, unit * 0.85f, FAINT, labelFace, Paint.Align.RIGHT);

        RectF body = new RectF(g, g + headH, w - g, h - g);
        column(c, body, L.t("ЭТОТ ПК", "THIS PC"), CYAN, myStats, myEvents, myOnline, true);
    }

    private void column(Canvas c, RectF t, String title, int accent, JSONObject stats, JSONArray evs, boolean online, boolean configured) {
        float rad = 18 * dp, pd = 14 * dp;
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, t.top, 0, t.bottom, TILE_TOP, TILE_BOTTOM, Shader.TileMode.CLAMP));
        c.drawRoundRect(t, rad, rad, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1 * dp);
        p.setColor(BORDER);
        c.drawRoundRect(t, rad, rad, p);

        float s = unit * 0.85f, y = t.top + pd + s;
        p.setStyle(Paint.Style.FILL);
        p.setColor(accent);
        c.drawCircle(t.left + pd + s * 0.3f, y - s * 0.33f, s * 0.28f, p);
        text(c, title, t.left + pd + s * 1.0f, y, s, DIM, labelFace, Paint.Align.LEFT);
        String state = !configured ? L.t("не настроен", "not set up") : online ? L.t("в сети", "online") : L.t("не в сети", "offline");
        text(c, state, t.right - pd, y, s, online ? GREEN : FAINT, labelFace, Paint.Align.RIGHT);
        y += s * 1.2f;

        List<Item> items = new ArrayList<>();
        if (online) items.addAll(current(stats));
        items.addAll(events(evs));
        float line = unit * 1.75f, ts = unit * 0.92f;
        if (items.isEmpty()) {
            float cy = (y + t.bottom) / 2f;
            String msg = !configured ? L.t("Адрес ещё не задан", "No address yet") : evs == null ? L.t("Ещё нет данных", "No data yet") : L.t("✓ Всё спокойно", "✓ All quiet");
            text(c, msg, t.centerX(), cy, unit * 1.3f, evs == null ? DIM : GREEN, numFace, Paint.Align.CENTER);
            if (evs != null && configured)
                text(c, L.t("ни синих экранов, ни сбоев за 14 дней", "no blue screens or crashes in 14 days"), t.centerX(), cy + unit * 1.6f, unit * 0.85f, FAINT, labelFace, Paint.Align.CENTER);
            return;
        }
        float whenW = unit * 6.2f;
        int shown = 0;
        for (Item it : items) {
            if (y + line > t.bottom - pd * 0.5f) {
                int left = items.size() - shown;
                text(c, L.t("… и ещё ", "… and ") + left, t.left + pd, y + line * 0.6f, ts * 0.9f, FAINT, labelFace, Paint.Align.LEFT);
                break;
            }
            y += line;
            int col = sevColor(it.sev);
            p.setColor(col);
            c.drawCircle(t.left + pd + ts * 0.3f, y - ts * 0.35f, ts * 0.28f, p);
            String w = it.now ? L.t("сейчас", "now") : when(it.t);
            text(c, w, t.left + pd + ts * 1.0f, y, ts * 0.85f, it.now ? col : FAINT, labelFace, Paint.Align.LEFT);
            float tx = t.left + pd + ts * 1.0f + whenW;
            text(c, fit(it.text, ts, labelFace, t.right - pd - tx), tx, y, ts, "warn".equals(it.sev) ? DIM : TEXT, labelFace, Paint.Align.LEFT);
            shown++;
        }
    }
}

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
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** What loads the PC: programs by processor or by memory, over the dashboard. A tap on one offers to close it. */
final class TopView extends View {
    interface Listener {
        void onPick(JSONObject app);
        void onOpen(boolean open);
    }

    private static final int TEXT = 0xFFF0F3F8, DIM = 0xFF98A3B8, GREEN = 0xFF22E3A0, YELLOW = 0xFFFFC53D, RED = 0xFFFF5A5F, PURPLE = 0xFFA879FF;
    private final float dp;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface bold = Typeface.create("sans-serif-condensed", Typeface.BOLD), medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final RectF card = new RectF(), cross = new RectF(), tabCpu = new RectF(), tabMem = new RectF();
    private final Listener listener;
    private final List<JSONObject> apps = new ArrayList<>();     // as the agent sent them
    private final List<JSONObject> shown = new ArrayList<>();    // sorted, the row i is at rows.get(i)
    private final List<RectF> rows = new ArrayList<>();
    private boolean memory;
    private long openedAt;
    private String closing = "", total = "", pressedId;
    private RectF pressed;

    TopView(Context c, Listener l) {
        super(c);
        listener = l;
        dp = c.getResources().getDisplayMetrics().density;
        setVisibility(GONE);
    }

    boolean isOpen() { return getVisibility() == VISIBLE; }

    void open(boolean byMemory) {
        memory = byMemory;
        apps.clear();
        closing = "";
        openedAt = SystemClock.elapsedRealtime();
        postInvalidateDelayed(8100);
        setVisibility(VISIBLE);
        setAlpha(0);
        animate().alpha(1).setDuration(140).start();
        listener.onOpen(true);
        sort();
    }

    void close() {
        if (!isOpen()) return;
        setVisibility(GONE);
        pressed = null;
        listener.onOpen(false);
    }

    void setData(JSONObject d) {
        JSONObject top = d.optJSONObject("top");
        if (!isOpen() || top == null || pressed != null) return;         // the list must not move under the finger
        JSONArray a = top.optJSONArray("list");
        if (a == null || a.length() == 0) return;
        apps.clear();
        for (int i = 0; i < a.length(); i++) if (a.optJSONObject(i) != null) apps.add(a.optJSONObject(i));
        JSONObject c = top.optJSONObject("closing");
        closing = c != null && "wait".equals(c.optString("state")) ? c.optString("id") : "";
        JSONObject cpu = d.optJSONObject("cpu"), ram = d.optJSONObject("ram");
        double used = ram == null ? Double.NaN : ram.optDouble("used"), free = ram == null ? Double.NaN : ram.optDouble("avail"), load = cpu == null ? Double.NaN : cpu.optDouble("load");
        cpuTotal = Double.isNaN(load) ? "" : L.t("всего ", "total ") + Math.round(load) + "%";
        memTotal = Double.isNaN(used + free) ? "" : String.format(L.LOCALE, L.t("занято %.1f из %.0f ГБ", "%.1f of %.0f GB used"), used, Math.ceil(used + free));
        sort();
    }

    private String cpuTotal = "", memTotal = "";

    private void sort() {
        shown.clear();
        shown.addAll(apps);
        final String key = memory ? "mem" : "cpu";
        shown.sort((x, y) -> Double.compare(y.optDouble(key), x.optDouble(key)));
        total = memory ? memTotal : cpuTotal;
        invalidate();
    }

    static String percent(JSONObject a) {
        double v = a.optDouble("cpu");
        return v < 0.05 ? "0%" : String.format(L.LOCALE, v < 9.95 ? "%.1f%%" : "%.0f%%", v);
    }

    static String size(JSONObject a) {
        double v = a.optDouble("mem");
        return v >= 1000 ? String.format(L.LOCALE, L.t("%.1f ГБ", "%.1f GB"), v / 1024) : Math.round(v) + L.t(" МБ", " MB");
    }

    // ---------- drawing ----------
    private float text(Canvas c, String s, float x, float y, float size, int color, Typeface f, Paint.Align a) {
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setTypeface(f);
        p.setTextSize(size);
        p.setTextAlign(a);
        p.setColor(color);
        c.drawText(s, x, y, p);
        return p.measureText(s);
    }

    private String cut(String s, float size, float width, Typeface f) {
        p.setTypeface(f);
        p.setTextSize(size);
        if (p.measureText(s) <= width) return s;
        int n = s.length();
        while (n > 1 && p.measureText(s.substring(0, n).trim() + "…") > width) n--;
        return s.substring(0, n).trim() + "…";
    }

    private void box(Canvas c, RectF r, float rad, int color, boolean stroke) {
        p.setShader(null);
        p.setStyle(stroke ? Paint.Style.STROKE : Paint.Style.FILL);
        p.setStrokeWidth(dp);
        p.setColor(color);
        c.drawRoundRect(r, rad, rad, p);
    }

    private void crossAt(Canvas c, float x, float y, float a, int color) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.8f * dp);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(color);
        c.drawLine(x - a, y - a, x + a, y + a, p);
        c.drawLine(x + a, y - a, x - a, y + a, p);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), pad = 14 * dp;
        boolean land = w > h;
        c.drawColor(0xB8000000);
        card.set(land ? 40 * dp : 10 * dp, land ? 10 * dp : 40 * dp, w - (land ? 40 : 10) * dp, h - (land ? 10 : 40) * dp);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, card.top, 0, card.bottom, 0xFF1A202E, 0xFF0F131B, Shader.TileMode.CLAMP));
        c.drawRoundRect(card, 18 * dp, 18 * dp, p);
        box(c, card, 18 * dp, 0x26FFFFFF, true);

        float bar = 52 * dp, mid = card.top + bar / 2 + 2 * dp;
        cross.set(card.right - 54 * dp, card.top, card.right, card.top + bar);
        crossAt(c, cross.centerX(), mid, 7 * dp, TEXT);
        float tw = 104 * dp, th = 32 * dp;
        tabMem.set(cross.left - tw, mid - th / 2, cross.left, mid + th / 2);
        tabCpu.set(tabMem.left - tw - 6 * dp, tabMem.top, tabMem.left - 6 * dp, tabMem.bottom);
        tab(c, tabCpu, L.t("Процессор", "CPU"), !memory);
        tab(c, tabMem, L.t("Память", "Memory"), memory);
        float left = card.left + pad + 2 * dp, room = tabCpu.left - left - 8 * dp;
        if (land) {
            float tl = text(c, L.t("Что грузит ноутбук", "What loads the PC"), left, mid + 6 * dp, 17 * dp, TEXT, medium, Paint.Align.LEFT);
            text(c, cut(total, 13 * dp, room - tl - 12 * dp, medium), left + tl + 12 * dp, mid + 5.5f * dp, 13 * dp, DIM, medium, Paint.Align.LEFT);
        }

        rows.clear();
        if (shown.isEmpty()) {
            text(c, SystemClock.elapsedRealtime() - openedAt < 8000 ? L.t("Считаю…", "Measuring…")
                    : L.t("Нет ответа. Обнови агент PocketRig на компьютере", "No answer. Update the PocketRig agent on the PC"), card.centerX(), card.centerY() + 10 * dp, 18 * dp, DIM, medium, Paint.Align.CENTER);
            return;
        }
        float g = 6 * dp, top = card.top + bar + 2 * dp, space = card.bottom - pad - top;
        int cols = land ? 2 : 1, lines = Math.max(1, (int) ((space + g) / (42 * dp + g))), n = Math.min(shown.size(), cols * lines);
        if (land) lines = Math.max(1, Math.min(lines, (n + 1) / 2));
        float cw = (card.width() - 2 * pad - (cols - 1) * g) / cols, rh = Math.min(52 * dp, (space - (lines - 1) * g) / lines);
        String key = memory ? "mem" : "cpu";
        double max = Math.max(memory ? 1 : 10, shown.get(0).optDouble(key));
        for (int i = 0; i < n; i++) {
            float x = card.left + pad + (i / lines) * (cw + g), y = top + (i % lines) * (rh + g);
            RectF r = new RectF(x, y, x + cw, y + rh);
            rows.add(r);
            drawRow(c, r, shown.get(i), shown.get(i).optDouble(key) / max);
        }
    }

    private void tab(Canvas c, RectF r, String s, boolean on) {
        box(c, r, r.height() / 2, on ? 0xFF2C3550 : 0x00000000, false);
        box(c, r, r.height() / 2, on ? 0x60FFFFFF : 0x24FFFFFF, true);
        text(c, s, r.centerX(), r.centerY() + 4.8f * dp, 13.5f * dp, on ? TEXT : DIM, medium, Paint.Align.CENTER);
    }

    private void drawRow(Canvas c, RectF r, JSONObject a, double share) {
        boolean can = a.optBoolean("close"), waits = a.optString("id").equals(closing), down = a.optString("id").equals(pressedId) && pressed != null;
        double cpu = a.optDouble("cpu");
        int color = memory ? PURPLE : cpu < 10 ? GREEN : cpu < 35 ? YELLOW : RED;
        box(c, r, 10 * dp, down ? 0x38FFFFFF : 0x12FFFFFF, false);
        c.save();
        c.clipRect(r.left, r.top, r.left + r.width() * (float) Math.max(0.012, Math.min(1, share)), r.bottom);
        box(c, r, 10 * dp, color & 0xFFFFFF | 0x34000000, false);
        c.restore();
        float base = r.centerY() + 5.2f * dp, x = r.right - 42 * dp;
        if (can && !waits) crossAt(c, r.right - 21 * dp, r.centerY(), 5.5f * dp, DIM);
        String main = memory ? size(a) : percent(a), side = memory ? percent(a) : size(a);
        if (waits) { main = L.t("закрывается…", "closing…"); side = ""; }
        text(c, main, x, base, waits ? 13 * dp : 17 * dp, waits ? YELLOW : TEXT, waits ? medium : bold, Paint.Align.RIGHT);
        float after = x - (waits ? 100 : 64) * dp;
        if (!side.isEmpty() && r.width() > 290 * dp) { text(c, side, after, base, 12.5f * dp, DIM, medium, Paint.Align.RIGHT); after -= 58 * dp; }
        text(c, cut(a.optString("name"), 14.5f * dp, after - r.left - 14 * dp, medium), r.left + 12 * dp, base, 14.5f * dp, can ? TEXT : DIM, medium, Paint.Align.LEFT);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = null;
                pressedId = null;
                for (int i = 0; i < rows.size() && i < shown.size(); i++)
                    if (rows.get(i).contains(x, y)) { pressed = rows.get(i); pressedId = shown.get(i).optString("id"); }
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressed = null;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                RectF was = pressed;
                pressed = null;
                invalidate();
                if (was != null) {
                    if (was.contains(x, y)) for (JSONObject a : shown) if (a.optString("id").equals(pressedId)) { tick(); listener.onPick(a); break; }
                } else if (tabCpu.contains(x, y) || tabMem.contains(x, y)) { tick(); memory = tabMem.contains(x, y); sort(); }
                else if (cross.contains(x, y) || !card.contains(x, y)) { tick(); close(); }
                return true;
        }
        return true;
    }

    private void tick() { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); }
}

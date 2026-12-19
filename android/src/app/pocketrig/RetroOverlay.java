package app.pocketrig;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/**
 * Easter egg: turns the whole app into an old green-phosphor CRT. The colour change is a filter on the root
 * layer; this view draws scanlines, vignette, curved dark corners, flicker and the power-on/off animation.
 */
class RetroOverlay extends View {
    private final View root;
    private final float dp;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scan = new Paint();
    private final Path frame = new Path();
    private final RectF r = new RectF();
    private final Random rnd = new Random();
    private boolean on;
    private long animAt = -1;
    private boolean animIn;
    private int fw, fh;
    private RadialGradient vignette;

    RetroOverlay(Context c, View root) {
        super(c);
        this.root = root;
        dp = c.getResources().getDisplayMetrics().density;
        setClickable(false);
        setFocusable(false);
        // 1 bright row, 2 dark rows: the scanline pattern, tiled
        Bitmap b = Bitmap.createBitmap(1, 3, Bitmap.Config.ARGB_8888);
        b.setPixel(0, 0, Color.TRANSPARENT);
        b.setPixel(0, 1, Color.argb(70, 0, 0, 0));
        b.setPixel(0, 2, Color.argb(110, 0, 0, 0));
        scan.setShader(new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
        setVisibility(GONE);
    }

    boolean isOn() { return on; }

    /** Switch the CRT look; animated like an old TV turning on/off. */
    void set(boolean enable, boolean animate) {
        if (enable) {
            on = true;
            applyFilter(true);
            setVisibility(VISIBLE);
            animIn = true;
            animAt = animate ? SystemClock.uptimeMillis() : -1;
        } else if (on) {
            if (animate) {
                animIn = false;
                animAt = SystemClock.uptimeMillis();
            } else {
                finishOff();
            }
        }
        invalidate();
    }

    private void finishOff() {
        on = false;
        animAt = -1;
        applyFilter(false);
        setVisibility(GONE);
    }

    private void applyFilter(boolean enable) {
        if (!enable) {
            root.setLayerType(LAYER_TYPE_NONE, null);
            return;
        }
        // luminance -> green phosphor, with a faint green floor so black glows a little
        float l = 1.25f;
        ColorMatrix m = new ColorMatrix(new float[]{
                0.06f * l, 0.12f * l, 0.02f * l, 0, 2,
                0.30f * l, 0.59f * l, 0.11f * l, 0, 10,
                0.09f * l, 0.18f * l, 0.03f * l, 0, 4,
                0, 0, 0, 1, 0});
        Paint lp = new Paint();
        lp.setColorFilter(new ColorMatrixColorFilter(m));
        root.setLayerType(LAYER_TYPE_HARDWARE, lp);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (!on) return;
        int w = getWidth(), h = getHeight();
        if (w != fw || h != fh) {
            fw = w; fh = h;
            frame.reset();
            frame.setFillType(Path.FillType.EVEN_ODD);
            frame.addRect(0, 0, w, h, Path.Direction.CW);
            float rad = 46 * dp;
            frame.addRoundRect(new RectF(4 * dp, 4 * dp, w - 4 * dp, h - 4 * dp), rad, rad, Path.Direction.CW);
            vignette = new RadialGradient(w / 2f, h / 2f, (float) Math.hypot(w, h) * 0.58f,
                    new int[]{0, 0, Color.argb(150, 0, 0, 0)}, new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP);
        }
        // scanlines + vignette + curved corners
        c.drawRect(0, 0, w, h, scan);
        p.setShader(vignette);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        p.setColor(Color.BLACK);
        c.drawPath(frame, p);
        // flicker and a slow rolling bright band
        long now = SystemClock.uptimeMillis();
        p.setColor(Color.argb(rnd.nextInt(14), 0, 0, 0));
        c.drawRect(0, 0, w, h, p);
        float band = (now % 6000) / 6000f * (h + 200 * dp) - 100 * dp;
        p.setColor(Color.argb(14, 120, 255, 150));
        c.drawRect(0, band, w, band + 60 * dp, p);

        if (animAt >= 0) {
            float t = (now - animAt) / 650f;
            if (t >= 1) {
                animAt = -1;
                if (!animIn) { finishOff(); return; }
            } else {
                float k = animIn ? t : 1 - t;
                // a line that opens vertically, then the picture fades in
                float open = k < 0.35f ? 0.004f + 0.02f * (k / 0.35f) : 0.024f + 0.976f * ((k - 0.35f) / 0.65f);
                float half = h * open / 2;
                p.setColor(Color.BLACK);
                c.drawRect(0, 0, w, h / 2f - half, p);
                c.drawRect(0, h / 2f + half, w, h, p);
                float lineW = k < 0.35f ? w * (0.2f + 0.8f * k / 0.35f) : w;
                p.setColor(Color.argb((int) (230 * (1 - Math.max(0, k - 0.35f) / 0.65f)), 200, 255, 210));
                r.set(w / 2f - lineW / 2, h / 2f - Math.max(half, 1.5f * dp), w / 2f + lineW / 2, h / 2f + Math.max(half, 1.5f * dp));
                c.drawRect(r, p);
            }
        }
        postInvalidateDelayed(animAt >= 0 ? 16 : 66);
    }
}

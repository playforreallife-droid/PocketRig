package app.pocketrig;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

import java.util.Random;

/** Animated weather background for the night clock. Everything is time-based, kept dim for a dark room. */
class WeatherScene {
    static final int CLEAR = 0, PARTLY = 1, CLOUDY = 2, FOG = 3, DRIZZLE = 4, RAIN = 5, SNOW = 6, STORM = 7;
    static final String[] DEMO_NAMES = {L.t("ясно", "clear"), L.t("переменная облачность", "partly cloudy"), L.t("пасмурно", "overcast"), L.t("туман", "fog"), L.t("морось", "drizzle"), L.t("дождь", "rain"), L.t("снег", "snow"), L.t("гроза", "thunderstorm")};

    static int typeFor(int code) {
        if (code == 0) return CLEAR;
        if (code == 1 || code == 2) return PARTLY;
        if (code == 3) return CLOUDY;
        if (code == 45 || code == 48) return FOG;
        if (code >= 51 && code <= 57) return DRIZZLE;
        if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) return RAIN;
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return SNOW;
        if (code >= 95) return STORM;
        return CLOUDY;
    }

    private final float dp;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Random rnd = new Random();
    private final Path path = new Path();
    private final RectF r = new RectF();

    private int w, h, type = -1;
    private boolean day;
    private long lastNanos;

    // stars: x, y, size, phase, speed
    private float[][] stars;
    // clouds: x, y, scale, speed, alpha, layer
    private float[][] clouds;
    private Bitmap cloudBmp;
    // drops / flakes: x, y, speed, len/size, phase
    private float[][] drops;
    // splashes: x, y, age
    private final float[][] splashes = new float[40][3];
    private int splashNext;
    // shooting star
    private float shootX, shootY, shootT = -1, nextShoot = 6;
    // lightning
    private float flashT = -1, nextFlash = 3;
    private final float[] bolt = new float[40];
    private int boltN;
    private float time;

    WeatherScene(float dp) { this.dp = dp; }

    private float rf(float a, float b) { return a + rnd.nextFloat() * (b - a); }

    private void setup(int w, int h, int type, boolean day) {
        this.w = w; this.h = h; this.type = type; this.day = day;
        int ns = day ? 0 : (type == CLEAR ? 140 : type == PARTLY ? 90 : type == CLOUDY ? 20 : 0);
        stars = new float[ns][];
        for (int i = 0; i < ns; i++) stars[i] = new float[]{rf(0, w), rf(0, h * 0.85f), rf(0.6f, 1.8f) * dp, rf(0, 6.28f), rf(0.6f, 2.2f)};
        int nc = type == CLEAR ? 0 : type == PARTLY ? 4 : type == FOG ? 7 : 8;
        clouds = new float[nc][];
        for (int i = 0; i < nc; i++) {
            float layer = i % 3;               // 0 far .. 2 near
            clouds[i] = new float[]{rf(-0.3f, 1.1f) * w, type == FOG ? rf(0.25f, 0.95f) * h : rf(-0.05f, 0.4f) * h,
                    (type == FOG ? 3.2f : 1.4f) * (0.7f + 0.35f * layer) * Math.min(w, h) / 1080f * 2.2f,
                    (6 + 9 * layer) * dp, type == FOG ? 0.18f : 0.22f + 0.12f * layer, layer};
        }
        int nd = type == RAIN ? 230 : type == STORM ? 300 : type == DRIZZLE ? 110 : type == SNOW ? 170 : 0;
        drops = new float[nd][];
        for (int i = 0; i < nd; i++) drops[i] = newDrop(true);
        for (float[] s : splashes) s[2] = -1;
        if (cloudBmp == null) cloudBmp = makeCloud();
    }

    private float[] newDrop(boolean anywhere) {
        float y = anywhere ? rf(-0.1f, 1f) * h : rf(-0.15f, -0.02f) * h;
        if (type == SNOW) return new float[]{rf(-0.1f, 1.1f) * w, y, rf(25, 60) * dp, rf(1.0f, 3.2f) * dp, rf(0, 6.28f)};
        boolean drizzle = type == DRIZZLE;
        return new float[]{rf(-0.2f, 1.1f) * w, y, (drizzle ? rf(260, 380) : rf(650, 900)) * dp, (drizzle ? rf(6, 10) : rf(14, 24)) * dp, 0};
    }

    /** A soft cloud made of radial puffs, rendered once and reused for every cloud. */
    private Bitmap makeCloud() {
        int bw = 512, bh = 256;
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint q = new Paint(Paint.ANTI_ALIAS_FLAG);
        float[][] puffs = {{150, 150, 95}, {250, 115, 115}, {350, 145, 95}, {205, 175, 85}, {305, 180, 90}, {420, 170, 70}, {95, 180, 65}};
        for (float[] pf : puffs) {
            q.setShader(new RadialGradient(pf[0], pf[1], pf[2], new int[]{Color.argb(150, 255, 255, 255), Color.argb(70, 255, 255, 255), 0},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(pf[0], pf[1], pf[2], q);
        }
        return b;
    }

    /** Draws one frame. wind is km/h, moonPhase 0..1 (0 = new, 0.5 = full). */
    void draw(Canvas c, int w, int h, int type, boolean day, float wind, float moonPhase) {
        if (w != this.w || h != this.h || type != this.type || day != this.day) setup(w, h, type, day);
        long now = System.nanoTime();
        float dt = lastNanos == 0 ? 0.016f : Math.min(0.05f, (now - lastNanos) / 1e9f);
        lastNanos = now;
        time += dt;
        float windX = Math.max(-1f, Math.min(1f, wind / 40f));

        sky(c);
        if (!day && stars.length > 0) drawStars(c, dt);
        if (!day && type <= CLOUDY) moon(c, moonPhase);
        if (day && type <= PARTLY) sun(c);
        if (type == STORM) lightning(c, dt);
        drawClouds(c, dt, windX);
        if (type == SNOW) snow(c, dt, windX);
        else if (drops.length > 0) rain(c, dt, windX);
    }

    private void sky(Canvas c) {
        int top, bottom;
        if (day) {
            top = type <= PARTLY ? Color.rgb(16, 32, 58) : Color.rgb(22, 26, 34);
            bottom = type <= PARTLY ? Color.rgb(6, 12, 24) : Color.rgb(8, 9, 12);
        } else {
            top = type == STORM ? Color.rgb(10, 10, 22) : type <= PARTLY ? Color.rgb(6, 10, 28) : Color.rgb(10, 12, 18);
            bottom = Color.rgb(0, 0, 3);
        }
        p.setShader(new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
    }

    private void drawStars(Canvas c, float dt) {
        p.setStyle(Paint.Style.FILL);
        for (float[] s : stars) {
            float a = 0.45f + 0.55f * (0.5f + 0.5f * (float) Math.sin(time * s[4] + s[3]));
            p.setColor(Color.argb((int) (170 * a), 200, 215, 255));
            c.drawCircle(s[0], s[1], s[2], p);
        }
        if (type != CLEAR) return;
        // shooting star every few seconds
        if (shootT < 0) {
            nextShoot -= dt;
            if (nextShoot <= 0) { shootT = 0; shootX = rf(0.2f, 0.9f) * w; shootY = rf(0.02f, 0.3f) * h; nextShoot = rf(7, 16); }
        } else {
            shootT += dt;
            float life = 0.9f;
            if (shootT > life) { shootT = -1; return; }
            float k = shootT / life;
            float len = 140 * dp, speed = 700 * dp;
            float hx = shootX - speed * shootT, hy = shootY + speed * 0.45f * shootT;
            float alpha = (float) Math.sin(Math.PI * k);
            p.setShader(new LinearGradient(hx, hy, hx + len, hy - len * 0.45f, Color.argb((int) (230 * alpha), 230, 240, 255), 0, Shader.TileMode.CLAMP));
            p.setStrokeWidth(2 * dp);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStyle(Paint.Style.STROKE);
            c.drawLine(hx, hy, hx + len, hy - len * 0.45f, p);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
        }
    }

    private void moon(Canvas c, float phase) {
        float R = Math.min(w, h) * 0.075f;
        float cx = w * 0.86f, cy = h * 0.2f;
        // glow
        p.setShader(new RadialGradient(cx, cy, R * 4, new int[]{Color.argb(55, 190, 205, 255), 0}, null, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, R * 4, p);
        p.setShader(null);
        // dark disc
        p.setColor(Color.argb(40, 150, 160, 190));
        c.drawCircle(cx, cy, R, p);
        // lit part: terminator is an ellipse whose width follows the phase
        float illum = (float) (1 - Math.cos(2 * Math.PI * phase)) / 2;     // 0 new .. 1 full
        boolean waxing = phase < 0.5f;
        path.reset();
        r.set(cx - R, cy - R, cx + R, cy + R);
        path.arcTo(r, -90, waxing ? 180 : -180, true);            // lit limb (right side when waxing)
        float ex = R * Math.abs(1 - 2 * illum);
        r.set(cx - ex, cy - R, cx + ex, cy + R);
        boolean gibbous = illum > 0.5f;
        path.arcTo(r, 90, (waxing == gibbous) ? 180 : -180, false);
        path.close();
        p.setColor(Color.rgb(205, 212, 228));
        p.setShadowLayer(R * 0.4f, 0, 0, Color.argb(120, 200, 215, 255));
        c.drawPath(path, p);
        p.clearShadowLayer();
        // a few soft craters on the lit side
        p.setColor(Color.argb(30, 80, 90, 120));
        c.save();
        c.clipPath(path);
        c.drawCircle(cx - R * 0.3f, cy - R * 0.25f, R * 0.18f, p);
        c.drawCircle(cx + R * 0.25f, cy + R * 0.3f, R * 0.24f, p);
        c.drawCircle(cx + R * 0.1f, cy - R * 0.45f, R * 0.1f, p);
        c.restore();
    }

    private void sun(Canvas c) {
        float R = Math.min(w, h) * 0.08f;
        float cx = w * 0.86f, cy = h * 0.2f;
        p.setShader(new RadialGradient(cx, cy, R * 5, new int[]{Color.argb(90, 255, 200, 110), Color.argb(25, 255, 170, 80), 0},
                new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, R * 5, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(3 * dp);
        for (int i = 0; i < 12; i++) {
            double a = time * 0.15 + i * Math.PI / 6;
            float pulse = 0.5f + 0.5f * (float) Math.sin(time * 1.3 + i);
            p.setColor(Color.argb((int) (60 + 60 * pulse), 255, 205, 120));
            float r1 = R * 1.35f, r2 = R * (1.7f + 0.25f * pulse);
            c.drawLine(cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1, cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2, p);
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(255, 214, 130));
        p.setShadowLayer(R * 0.6f, 0, 0, Color.argb(160, 255, 190, 90));
        c.drawCircle(cx, cy, R, p);
        p.clearShadowLayer();
    }

    private void drawClouds(Canvas c, float dt, float windX) {
        if (clouds.length == 0) return;
        int tint = type == STORM ? Color.rgb(70, 72, 92) : type >= DRIZZLE ? Color.rgb(110, 116, 132)
                : day ? Color.rgb(200, 208, 222) : Color.rgb(120, 130, 155);
        Paint q = new Paint(Paint.FILTER_BITMAP_FLAG);
        q.setColorFilter(new PorterDuffColorFilter(tint, PorterDuff.Mode.MULTIPLY));
        float dir = windX >= 0 ? 1 : -1;
        for (int layer = 0; layer < 3; layer++)
            for (float[] cl : clouds) {
                if ((int) cl[5] != layer) continue;
                float cw = cloudBmp.getWidth() * cl[2], ch = cloudBmp.getHeight() * cl[2] * (type == FOG ? 0.45f : 1f);
                cl[0] += dir * cl[3] * (0.6f + Math.abs(windX)) * dt;
                if (dir > 0 && cl[0] > w + cw * 0.1f) cl[0] = -cw;
                if (dir < 0 && cl[0] < -cw) cl[0] = w + cw * 0.1f;
                float bob = (float) Math.sin(time * 0.2f + cl[1]) * 4 * dp;
                float lit = type == STORM && flashT >= 0 ? 1.8f : 1f;      // clouds light up in a flash
                q.setAlpha(Math.min(255, (int) (255 * cl[4] * lit)));
                r.set(cl[0], cl[1] + bob, cl[0] + cw, cl[1] + bob + ch);
                c.drawBitmap(cloudBmp, null, r, q);
            }
    }

    private void rain(Canvas c, float dt, float windX) {
        float slant = 0.18f + windX * 0.35f;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth((type == DRIZZLE ? 1.2f : 1.6f) * dp);
        p.setColor(type == STORM ? Color.argb(110, 170, 185, 220) : Color.argb(type == DRIZZLE ? 80 : 95, 150, 180, 230));
        for (int i = 0; i < drops.length; i++) {
            float[] d = drops[i];
            float dy = d[2] * dt;
            d[1] += dy;
            d[0] -= dy * slant;
            if (d[1] > h) {
                if (type != DRIZZLE && rnd.nextFloat() < 0.35f) {
                    float[] s = splashes[splashNext];
                    splashNext = (splashNext + 1) % splashes.length;
                    s[0] = d[0]; s[1] = h - rf(2, 18) * dp; s[2] = 0;
                }
                drops[i] = newDrop(false);
                continue;
            }
            float len = d[3];
            c.drawLine(d[0], d[1], d[0] + len * slant, d[1] - len, p);
        }
        p.setStrokeWidth(1.2f * dp);
        for (float[] s : splashes) {
            if (s[2] < 0) continue;
            s[2] += dt;
            float k = s[2] / 0.35f;
            if (k >= 1) { s[2] = -1; continue; }
            p.setColor(Color.argb((int) (110 * (1 - k)), 160, 190, 235));
            float rw = (4 + 14 * k) * dp;
            r.set(s[0] - rw, s[1] - rw * 0.3f, s[0] + rw, s[1] + rw * 0.3f);
            c.drawOval(r, p);
        }
        p.setStyle(Paint.Style.FILL);
    }

    private void snow(Canvas c, float dt, float windX) {
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < drops.length; i++) {
            float[] f = drops[i];
            f[1] += f[2] * dt;
            f[4] += dt * 1.3f;
            f[0] += (float) Math.sin(f[4]) * 18 * dp * dt + windX * 40 * dp * dt;
            if (f[1] > h + 10 * dp) { drops[i] = newDrop(false); continue; }
            if (f[0] < -20 * dp) f[0] = w + 10 * dp;
            if (f[0] > w + 20 * dp) f[0] = -10 * dp;
            float size = f[3];
            int a = (int) (90 + 120 * (size / (3.2f * dp)));
            p.setColor(Color.argb(Math.min(220, a), 225, 232, 245));
            c.drawCircle(f[0], f[1], size, p);
        }
    }

    private void lightning(Canvas c, float dt) {
        if (flashT < 0) {
            nextFlash -= dt;
            if (nextFlash <= 0) {
                flashT = 0;
                nextFlash = rf(4, 10);
                // zigzag bolt from the clouds down
                float x = rf(0.15f, 0.85f) * w, y = h * 0.08f;
                boltN = 0;
                while (boltN < bolt.length - 1 && y < h * 0.7f) {
                    bolt[boltN++] = x; bolt[boltN++] = y;
                    x += rf(-40, 40) * dp; y += rf(25, 55) * dp;
                }
            }
            return;
        }
        flashT += dt;
        if (flashT > 0.7f) { flashT = -1; return; }
        // two flickers then fade
        float a = flashT < 0.08f ? 1f : flashT < 0.16f ? 0.25f : flashT < 0.24f ? 0.85f : Math.max(0, 1 - (flashT - 0.24f) / 0.46f) * 0.6f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb((int) (55 * a), 190, 200, 255));
        c.drawRect(0, 0, w, h, p);
        if (flashT < 0.3f && boltN >= 4) {
            path.reset();
            path.moveTo(bolt[0], bolt[1]);
            for (int i = 2; i < boltN; i += 2) path.lineTo(bolt[i], bolt[i + 1]);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(2.5f * dp);
            p.setColor(Color.argb((int) (230 * a), 225, 230, 255));
            p.setShadowLayer(10 * dp, 0, 0, Color.argb((int) (200 * a), 150, 170, 255));
            c.drawPath(path, p);
            p.clearShadowLayer();
            p.setStyle(Paint.Style.FILL);
        }
    }

    /** Fraction of the synodic month, 0 = new moon, 0.5 = full. */
    static float moonPhase(long millis) {
        double days = (millis - 947182440000L) / 86400000.0;   // new moon 2000-01-06 18:14 UTC
        double ph = (days % 29.530588853) / 29.530588853;
        if (ph < 0) ph += 1;
        return (float) ph;
    }
}

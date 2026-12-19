package app.pocketrig;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import android.view.TextureView;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The laptop's screen, live. One finger is the mouse (move = cursor, tap = click, hold = right click, tap then move = drag),
 * two fingers zoom and move the picture.
 */
public class ScreenView extends View {
    interface Listener {
        void onBack();
        void onKeyboard();
    }

    private static final int TEXT = Color.rgb(240, 243, 248), DIM = Color.rgb(128, 138, 156);
    private static final int PILL = Color.argb(170, 20, 24, 34), BORDER = Color.argb(40, 255, 255, 255);

    private final float dp;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface face = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final RectF dst = new RectF(), backR = new RectF(), kbdR = new RectF(), fitR = new RectF();

    private InputLink.HostSource src;
    private InputLink link;
    private Listener listener;

    private volatile String status = L.t("Подключаюсь…", "Connecting…");
    private volatile float fps;
    private volatile boolean running;
    private Thread thread;

    // video (H.264 from the agent, decoded by the phone's hardware)
    static final int VIDEO_PORT = 28263;
    private TextureView videoView;
    private volatile SurfaceTexture texture;
    private volatile boolean videoOn;
    private volatile int videoW, videoH;
    private volatile int rendered;
    private final RectF lastTransform = new RectF();
    private final Matrix tvMatrix = new Matrix();

    // view: zoom around the picture, pan in screen pixels
    private float zoom = 1, panX, panY;

    // touch
    private int mode;                       // 0 none, 1 one finger, 2 two fingers, 3 ui button
    private float downX, downY, lastMidX, lastMidY, lastDist;
    private long downAt;
    private boolean dragging, longDone, hovering, dragArmed;
    private long lastTapAt;
    private float lastTapX, lastTapY;
    private String uiHit;
    private final Runnable longPress = () -> {
        if (mode == 1 && !dragging) {
            longDone = true;
            float[] f = toScreen(downX, downY);
            if (f != null && link != null) { link.point(f[0], f[1]); link.button("r", "c"); }
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
    };

    public ScreenView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
    }

    /** The video surface under this view; the picture is drawn there when the laptop sends H.264. */
    void setVideoView(TextureView tv) {
        videoView = tv;
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { texture = st; }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { lastTransform.set(0, 0, 0, 0); invalidate(); }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { texture = null; return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
    }

    void setSource(InputLink.HostSource s) { src = s; }
    void setLink(InputLink l) { link = l; }
    void setListener(Listener l) { listener = l; }

    synchronized void start() {
        if (running) return;
        running = true;
        status = L.t("Подключаюсь…", "Connecting…");
        thread = new Thread(this::loop, "screen");
        thread.start();
    }

    synchronized void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        thread = null;
    }

    // ---------- network ----------
    private void loop() {
        while (running) {
            if (texture == null) { sleep(100); continue; }     // the surface appears right after the page
            if (!runVideo() && running) {
                if (status == null) status = L.t("Нет связи с ПК", "No connection to the PC");
                postInvalidate();
                sleep(1000);
            }
        }
    }

    /** One video session; false when it failed (the loop shows why and tries again). */
    private boolean runVideo() {
        String host = src == null ? null : src.host(), token = src == null ? null : src.token();
        if (host == null || token == null) {
            status = token == null ? L.t("Телефон не подключён к ПК: меню → «Подключить ПК по коду»", "Phone not paired: menu → \"Pair a PC with a code\"") : L.t("Нет связи с ПК", "No connection to the PC");
            postInvalidate();
            sleep(1000);
            return true;                                   // not the video's fault
        }
        boolean usb = MainActivity.USB_HOST.equals(host);
        MediaCodec codec = null;
        Surface surface = null;
        HandlerThread ht = null;
        final LinkedBlockingQueue<Integer> free = new LinkedBlockingQueue<>();
        try (Socket sk = new Socket()) {
            sk.setTcpNoDelay(true);
            sk.setReceiveBufferSize(1 << 20);
            sk.connect(new InetSocketAddress(host, VIDEO_PORT), 2000);
            sk.setSoTimeout(8000);
            OutputStream out = sk.getOutputStream();
            out.write(("AUTH " + token + (usb ? " 60 10000" : " 30 4000") + "\n").getBytes("UTF-8"));
            out.flush();
            DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(sk.getInputStream(), 1 << 16));
            String hello = readLine(in);
            if (hello == null || !hello.startsWith("OK")) {
                if ("DENIED".equals(hello)) status = L.t("ПК не принял пароль — подключи телефон заново", "The PC rejected the password — pair the phone again");
                else if (hello != null && hello.startsWith("ERR")) status = L.t("На ПК не запускается видео (нужен FFmpeg)", "Video does not start on the PC (FFmpeg needed)");
                else status = L.t("ПК не отвечает — агент обновлён?", "The PC does not answer — is the agent up to date?");
                return false;
            }
            sk.setSoTimeout(5000);
            byte[] config = null;
            boolean waitKey = true;
            byte[] data = new byte[1 << 18];
            int framesAt = 0; long fpsAt = SystemClock.uptimeMillis();
            while (running && texture != null) {
                int len = in.readInt();
                int flag = in.readUnsignedByte();
                if (len < 0 || len > (8 << 20)) return false;
                if (len > data.length) data = new byte[len + (len >> 1)];
                in.readFully(data, 0, len);
                if (flag == 1) {                                  // SPS + PPS: (re)start the decoder when they change
                    byte[] cfg = Arrays.copyOf(data, len);
                    if (codec != null && Arrays.equals(cfg, config)) continue;
                    if (codec != null) { try { codec.stop(); codec.release(); } catch (Exception ignored) { } codec = null; }
                    if (surface != null) surface.release();
                    config = cfg;
                    int split = 4;
                    while (split + 3 < len && !(data[split] == 0 && data[split + 1] == 0 && data[split + 2] == 0 && data[split + 3] == 1)) split++;
                    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg, 0, split));
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(cfg, split, len - split));
                    if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    fmt.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    SurfaceTexture st = texture;
                    if (st == null) return true;
                    surface = new Surface(st);
                    codec = MediaCodec.createDecoderByType("video/avc");
                    if (ht == null) { ht = new HandlerThread("decoder"); ht.start(); }
                    free.clear();
                    codec.setCallback(new MediaCodec.Callback() {
                        @Override public void onInputBufferAvailable(MediaCodec mc, int i) { free.offer(i); }
                        @Override public void onOutputBufferAvailable(MediaCodec mc, int i, MediaCodec.BufferInfo info) {
                            try { mc.releaseOutputBuffer(i, true); rendered++; } catch (Exception ignored) { }
                        }
                        @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) { }
                        @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat f) {
                            int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
                            if (f.containsKey("crop-right")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
                            if (f.containsKey("crop-bottom")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
                            videoW = w; videoH = h;
                            postInvalidate();
                        }
                    }, new Handler(ht.getLooper()));
                    codec.configure(fmt, surface, null, 0);
                    codec.start();
                    waitKey = true;
                    continue;
                }
                if (codec == null) continue;
                if (waitKey && flag != 2) continue;               // start from a key frame
                waitKey = false;
                Integer idx = free.poll(200, TimeUnit.MILLISECONDS);
                if (idx == null) { waitKey = true; continue; }    // decoder stuck: skip to the next key frame
                ByteBuffer bb = codec.getInputBuffer(idx);
                bb.clear();
                bb.put(data, 0, len);
                codec.queueInputBuffer(idx, 0, len, System.nanoTime() / 1000, 0);
                if (!videoOn) {
                    if (videoW == 0) { videoW = 1920; videoH = 1080; }
                    videoOn = true;
                    status = null;
                    post(() -> { lastTransform.set(0, 0, 0, 0); invalidate(); });
                }
                long now = SystemClock.uptimeMillis();
                if (now - fpsAt >= 1000) {
                    fps = (rendered - framesAt) * 1000f / (now - fpsAt);
                    framesAt = rendered; fpsAt = now;
                    postInvalidate();
                }
            }
            return true;
        } catch (Exception e) {
            status = null;
            return false;
        } finally {
            videoOn = false;
            if (codec != null) { try { codec.stop(); } catch (Exception ignored) { } try { codec.release(); } catch (Exception ignored) { } }
            if (surface != null) surface.release();
            if (ht != null) ht.quitSafely();
            post(() -> { if (videoView != null) videoView.setTransform(null); lastTransform.set(0, 0, 0, 0); invalidate(); });
        }
    }

    private static String readLine(DataInputStream in) throws java.io.IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) >= 0 && c != '\n'; ) if (b.length() < 200) b.append((char) c);
        return b.toString().trim();
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    // ---------- geometry ----------
    /** Where the picture is drawn, from its size, the zoom and the pan. */
    private boolean layoutPicture(int bw, int bh) {
        if (bw <= 0 || bh <= 0) return false;
        float w = getWidth(), h = getHeight();
        float s = Math.min(w / bw, h / bh) * zoom;
        float dw = bw * s, dh = bh * s;
        // keep the picture covering the view (or centred when smaller)
        float maxX = Math.max(0, (dw - w) / 2), maxY = Math.max(0, (dh - h) / 2);
        panX = Math.max(-maxX, Math.min(maxX, panX));
        panY = Math.max(-maxY, Math.min(maxY, panY));
        float l = (w - dw) / 2 + panX, t = (h - dh) / 2 + panY;
        dst.set(l, t, l + dw, t + dh);
        return true;
    }

    /** Touch point -> fractions of the laptop screen, or null outside the picture. */
    private float[] toScreen(float x, float y) {
        if (dst.width() <= 0) return null;
        float fx = (x - dst.left) / dst.width(), fy = (y - dst.top) / dst.height();
        if (fx < 0 || fx > 1 || fy < 0 || fy > 1) return null;
        return new float[]{fx, fy};
    }

    // ---------- drawing ----------
    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (videoOn && videoView != null && layoutPicture(videoW, videoH)) {
            if (!dst.equals(lastTransform)) {                   // the video surface is stretched to the view: map it onto dst
                lastTransform.set(dst);
                tvMatrix.setScale(dst.width() / Math.max(1, videoView.getWidth()), dst.height() / Math.max(1, videoView.getHeight()));
                tvMatrix.postTranslate(dst.left, dst.top);
                videoView.setTransform(tvMatrix);
            }
        }
        float ts = 13 * dp, g = 10 * dp, ph = 38 * dp;
        p.setTypeface(face);
        p.setTextSize(ts);
        // buttons on the left, over the black bar (or the picture when zoomed)
        backR.set(g, g, g + ph * 1.25f, g + ph);
        kbdR.set(g, h - g - ph, g + ph * 1.25f, h - g);
        pill(c, backR, "‹");
        pill(c, kbdR, "⌨");
        if (zoom > 1.01f) {
            float fw = p.measureText("1:1") + ts * 2;
            fitR.set(w - g - fw, h - g - ph, w - g, h - g);
            pill(c, fitR, "1:1");
        } else fitR.setEmpty();
        // status, top right
        String s = status;
        String line = s != null ? s : String.format(java.util.Locale.US, L.t("%.0f к/с", "%.0f fps"), fps);
        p.setColor(s != null ? TEXT : DIM);
        p.setTextAlign(Paint.Align.RIGHT);
        c.drawText(line, w - g, g + ts * 1.4f, p);
        p.setTextAlign(Paint.Align.LEFT);
        if (!videoOn && s != null) {
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(18 * dp);
            p.setColor(TEXT);
            c.drawText(L.t("Экран ПК", "PC screen"), w / 2, h / 2 - 10 * dp, p);
            p.setTextSize(ts);
            p.setColor(DIM);
            c.drawText(s, w / 2, h / 2 + 16 * dp, p);
            p.setTextAlign(Paint.Align.LEFT);
        }
    }

    private void pill(Canvas c, RectF r, String label) {
        boolean down = label.equals(uiHit == null ? null : uiLabel(uiHit));
        p.setStyle(Paint.Style.FILL);
        p.setColor(down ? Color.argb(220, 60, 70, 95) : PILL);
        c.drawRoundRect(r, r.height() / 2, r.height() / 2, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp);
        p.setColor(BORDER);
        c.drawRoundRect(r, r.height() / 2, r.height() / 2, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(TEXT);
        float old = p.getTextSize();
        if (label.length() == 1) p.setTextSize(r.height() * 0.5f);
        p.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(label, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2, p);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTextSize(old);
    }

    private static String uiLabel(String id) { return "back".equals(id) ? "‹" : "kbd".equals(id) ? "⌨" : "1:1"; }

    // ---------- touch ----------
    private String uiAt(float x, float y) {
        float pad = 6 * dp;
        if (inflate(backR, pad).contains(x, y)) return "back";
        if (inflate(kbdR, pad).contains(x, y)) return "kbd";
        if (!fitR.isEmpty() && inflate(fitR, pad).contains(x, y)) return "fit";
        return null;
    }

    private static RectF inflate(RectF r, float d) { return new RectF(r.left - d, r.top - d, r.right + d, r.bottom + d); }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float slop = 10 * dp;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = e.getX(); downY = e.getY();
                downAt = SystemClock.uptimeMillis();
                dragging = false; longDone = false; hovering = false;
                dragArmed = downAt - lastTapAt < 320 && Math.hypot(downX - lastTapX, downY - lastTapY) < 60 * dp;
                uiHit = uiAt(downX, downY);
                if (uiHit != null) { mode = 3; performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); invalidate(); return true; }
                mode = 1;
                if (toScreen(downX, downY) != null) postDelayed(longPress, 550);
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (mode == 3) return true;
                removeCallbacks(longPress);
                if (mode == 1 && dragging && link != null) link.button("l", "u");    // a drag turned into a pinch: let go
                mode = 2;
                if (e.getPointerCount() >= 2) {
                    lastMidX = (e.getX(0) + e.getX(1)) / 2; lastMidY = (e.getY(0) + e.getY(1)) / 2;
                    lastDist = dist(e);
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (mode == 1) {
                    float x = e.getX(), y = e.getY();
                    if (!dragging && !hovering && !longDone && Math.hypot(x - downX, y - downY) > slop) {
                        removeCallbacks(longPress);
                        float[] f = toScreen(downX, downY);
                        if (f != null && link != null) {
                            if (dragArmed) {                           // tap, then touch and move: drag with the left button
                                dragging = true;
                                link.point(f[0], f[1]);
                                link.button("l", "d");
                            } else hovering = true;                    // plain move: the cursor just follows the finger
                        }
                    }
                    if ((dragging || hovering) && link != null) {
                        float[] f = toScreen(x, y);
                        if (f != null) link.point(f[0], f[1]);
                    }
                } else if (mode == 2 && e.getPointerCount() >= 2) {
                    float mx = (e.getX(0) + e.getX(1)) / 2, my = (e.getY(0) + e.getY(1)) / 2, d = dist(e);
                    float nz = Math.max(1f, Math.min(5f, zoom * (lastDist > 0 ? d / lastDist : 1)));
                    float k = nz / zoom;
                    // zoom around the fingers' midpoint, and follow them
                    float cx = getWidth() / 2f, cy = getHeight() / 2f;
                    // picture centre = cx + panX; scale it about the old midpoint, then move with the fingers
                    panX = lastMidX + (cx + panX - lastMidX) * k + (mx - lastMidX) - cx;
                    panY = lastMidY + (cy + panY - lastMidY) * k + (my - lastMidY) - cy;
                    zoom = nz;
                    panX = (zoom <= 1.001f) ? 0 : panX;
                    panY = (zoom <= 1.001f) ? 0 : panY;
                    lastMidX = mx; lastMidY = my; lastDist = d;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (mode == 2 && e.getPointerCount() == 2) {           // one finger stays: keep it for panning only
                    int keep = e.getActionIndex() == 0 ? 1 : 0;
                    lastMidX = e.getX(keep); lastMidY = e.getY(keep);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longPress);
                boolean cancel = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                float x = e.getX(), y = e.getY();
                if (mode == 3) {
                    String hit = uiHit;
                    uiHit = null;
                    invalidate();
                    if (!cancel && hit != null && hit.equals(uiAt(x, y))) {
                        if ("back".equals(hit) && listener != null) listener.onBack();
                        else if ("kbd".equals(hit) && listener != null) listener.onKeyboard();
                        else if ("fit".equals(hit)) { zoom = 1; panX = panY = 0; }
                    }
                } else if (mode == 1) {
                    if (dragging) {
                        if (link != null) link.button("l", "u");
                    } else if (hovering) {
                        // the cursor stays where the finger left it
                    } else if (!longDone && !cancel) {
                        // swipe right starting at the left edge: back
                        if (downX < 30 * dp && x - downX > getWidth() * 0.15f) { if (listener != null) listener.onBack(); }
                        else {
                            float[] f = toScreen(x, y);
                            if (f != null && link != null) {
                                link.point(f[0], f[1]);
                                link.button("l", "c");
                                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                                lastTapAt = SystemClock.uptimeMillis(); lastTapX = x; lastTapY = y;
                            }
                        }
                    }
                }
                mode = 0;
                dragging = false;
                return true;
            }
        }
        return true;
    }

    private static float dist(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }
}

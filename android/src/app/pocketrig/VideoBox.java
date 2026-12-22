package app.pocketrig;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * One video, shown over a tile of the dashboard or on the whole screen: YouTube through its own embedded player,
 * or a file streamed from the PC. Our buttons sit beside the player, never on top of it.
 * Over a tile only the buttons catch touches; the rest goes to the dashboard below, so taps and swipes work as usual.
 */
@SuppressLint({"ViewConstructor", "SetJavaScriptEnabled"})
final class VideoBox extends ViewGroup {
    interface Listener {
        void onClosed(long id, int code);           // 0 = watched to the end or closed here, else what went wrong
        void onFull(boolean full);
    }

    private static final int MEMORY = 900;
    private final float dp;
    private final TextView title;
    private final Icon play, size, close;
    private final Listener listener;
    private WebView web;
    private long id;
    private boolean full, playing, held;
    private final RectF tile = new RectF();

    VideoBox(Context c, Listener l) {
        super(c);
        listener = l;
        dp = c.getResources().getDisplayMetrics().density;
        setBackgroundColor(0xFF0B0E14);
        title = new TextView(c);
        title.setTextColor(0xFFC3CBDA);
        title.setTextSize(12);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER_VERTICAL);
        play = new Icon(c, L.t("Пауза", "Pause"), v -> js(playing ? "pauseIt()" : "playIt()"));
        size = new Icon(c, L.t("Свернуть", "Back to the tile"), v -> setFull(false));
        close = new Icon(c, L.t("Закрыть видео", "Close the video"), v -> close(0));
        play.shape = 'p';
        size.shape = 's';
        close.shape = 'x';
        addView(title);
        addView(play);
        addView(size);
        addView(close);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), full ? 0 : 18 * dp); }
        });
        setClipToOutline(true);
        setVisibility(GONE);
    }

    boolean isOpen() { return web != null; }
    boolean isFull() { return web != null && full; }
    long id() { return id; }

    // ---------- the two kinds of player page ----------
    private static final String HEAD = "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<meta name=referrer content=strict-origin-when-cross-origin><style>html,body{margin:0;height:100%;background:#000;overflow:hidden}"
            + "#p,video{position:absolute;left:0;top:0;width:100%;height:100%;border:0}</style></head><body>";
    /** hold() pauses while nobody can see the video, release() goes on only when it was playing before. */
    private static final String HOLD = "var held=false,on=false;function st(s){on=s==1;Phone.state(s)}"
            + "function hold(){if(on){held=true;pauseIt()}}function release(){if(held){held=false;playIt()}}";

    void openYouTube(long id, String name, String video, int start) {
        if (!video.matches("[A-Za-z0-9_-]{11}")) { listener.onClosed(id, 2); return; }
        String site = "https://app.pocketrig";            // YouTube plays only for a page that says who it is
        open(id, name, site + "/", HEAD + "<div id=p></div><script>" + HOLD
                + "var pl;function pauseIt(){pl&&pl.pauseVideo&&pl.pauseVideo()}function playIt(){pl&&pl.playVideo&&pl.playVideo()}"
                + "function onYouTubeIframeAPIReady(){pl=new YT.Player('p',{videoId:'" + video + "',playerVars:{autoplay:1,playsinline:1,fs:0,rel:0,hl:'" + (L.RU ? "ru" : "en") + "',start:" + Math.max(0, start)
                + ",origin:'" + site + "'},events:{onReady:function(e){if(!held)e.target.playVideo()},onStateChange:function(e){st(e.data)},onError:function(e){Phone.failed(e.data)}}})}"
                + "</script><script src='https://www.youtube.com/iframe_api' onerror='Phone.failed(999)'></script></body></html>");
    }

    void openFile(long id, String name, String address) {
        open(id, name, address.substring(0, address.indexOf('/', 8) + 1), HEAD
                + "<video id=v autoplay playsinline " + (full ? "controls " : "") + "disablepictureinpicture controlslist='nofullscreen nodownload noremoteplayback' src='" + address + "'></video><script>" + HOLD
                + "var v=document.getElementById('v');function pauseIt(){v.pause()}function playIt(){v.play()}function big(b){v.controls=b}"
                + "v.onloadedmetadata=function(){if(!v.videoWidth)Phone.failed(1004)};v.onplaying=function(){st(1)};v.onpause=function(){if(!v.ended)st(2)};v.onended=function(){st(0)};"
                + "v.onerror=function(){Phone.failed(1000+(v.error?v.error.code:4))}</script></body></html>");
    }

    private void open(long id, String name, String base, String page) {
        drop();
        this.id = id;
        held = false;
        playing = true;
        play.shape = 'p';
        title.setText(name);
        web = new WebView(getContext());
        web.setBackgroundColor(Color.BLACK);
        web.setFocusable(false);                                // must not take the focus from the hidden keyboard field
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public Bitmap getDefaultVideoPoster() { return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888); }
        });
        final WebView mine = web;
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest q) { return q.isForMainFrame(); }   // links lead nowhere from here
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                if (mine == web) close(MEMORY);
                return true;
            }
        });
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface public void state(int s) { post(() -> { if (mine == web) onState(s); }); }
            @JavascriptInterface public void failed(int code) { post(() -> { if (mine == web) close(code == 0 ? 1 : code); }); }
        }, "Phone");
        addView(web, 0, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));     // with "wrap content" the page would get no height
        web.loadDataWithBaseURL(base, page, "text/html", "utf-8", null);
        setVisibility(VISIBLE);
        requestLayout();
    }

    private void onState(int s) {
        if (s == 0) { close(0); return; }
        if (s != 1 && s != 2) return;
        playing = s == 1;
        play.shape = playing ? 'p' : 'r';
        play.setContentDescription(playing ? L.t("Пауза", "Pause") : L.t("Продолжить", "Play"));
        play.invalidate();
    }

    private void js(String code) { if (web != null) web.evaluateJavascript(code, null); }

    /** Paused while it is out of sight: another page, another app, the night clock. */
    void setHeld(boolean h) {
        if (web == null || h == held) return;
        held = h;
        js(h ? "hold()" : "release()");
    }

    void close(int code) {
        if (web == null) return;
        long was = id;
        drop();
        setVisibility(GONE);
        if (full) setFull(false);
        listener.onClosed(was, code);
    }

    private void drop() {
        if (web == null) return;
        WebView w = web;
        web = null;
        removeView(w);
        w.destroy();
    }

    // ---------- place on the screen ----------
    void setTile(RectF r) {
        if (r.equals(tile)) return;
        tile.set(r);
        if (!full) applyPlace();
    }

    void setFull(boolean f) {
        if (f == full || f && web == null) return;
        full = f;
        js("window.big&&big(" + f + ")");                       // the player's own controls only fit the whole screen
        applyPlace();
        listener.onFull(f);
    }

    private void applyPlace() {
        FrameLayout.LayoutParams p = full ? new FrameLayout.LayoutParams(-1, -1)
                : new FrameLayout.LayoutParams(Math.round(tile.width()), Math.round(tile.height()));
        if (!full) { p.leftMargin = Math.round(tile.left); p.topMargin = Math.round(tile.top); }
        setLayoutParams(p);
        invalidateOutline();
        requestLayout();
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        setMeasuredDimension(MeasureSpec.getSize(ws), MeasureSpec.getSize(hs));
    }

    private void put(View v, float l, float t, float r, float b) {
        boolean shown = r > l && b > t;
        v.setVisibility(shown ? VISIBLE : INVISIBLE);
        int w = Math.max(0, Math.round(r) - Math.round(l)), h = Math.max(0, Math.round(b) - Math.round(t));
        v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        v.layout(Math.round(l), Math.round(t), Math.round(l) + w, Math.round(t) + h);
    }

    private float bar() { return 32 * dp; }
    private float icon() { return 42 * dp; }

    @Override
    protected void onLayout(boolean changed, int l0, int t0, int r0, int b0) {
        float w = r0 - l0, h = b0 - t0, k = 60 * dp;
        invalidateOutline();
        if (!full && w > h * 2.4f) {                            // a low wide tile: the player on the left as high as the tile, the rest beside it
            float b = bar(), i = icon(), v = Math.min(h * 16 / 9, w - 2 * i - 8 * dp);
            title.setMaxLines(3);
            put(title, v + 14 * dp, b + 2 * dp, w - 14 * dp, h - 8 * dp);
            put(play, w - 2 * i, 0, w - i, b);
            put(close, w - i, 0, w, b);
            put(size, 0, 0, 0, 0);
            if (web != null) put(web, 0, 0, v, h);
        } else if (!full) {                                     // over a tile: a thin bar, the player under it
            title.setMaxLines(1);
            float b = bar(), i = icon();
            put(title, 14 * dp, 0, w - 2 * i, b);
            put(play, w - 2 * i, 0, w - i, b);
            put(close, w - i, 0, w, b);
            put(size, 0, 0, 0, 0);
            if (web != null) put(web, 0, b, w, h);
        } else if (w > h) {                                     // the phone is wider than a video, so the buttons cost nothing on the side
            put(title, 0, 0, 0, 0);
            put(play, 0, 0, 0, 0);
            put(close, w - k, 0, w, k);
            put(size, w - k, h - k, w, h);
            if (web != null) put(web, 0, 0, w - k, h);
        } else {
            title.setMaxLines(1);
            put(title, 16 * dp, 0, w - 2 * k, k);
            put(play, 0, 0, 0, 0);
            put(size, w - 2 * k, 0, w - k, k);
            put(close, w - k, 0, w, k);
            if (web != null) put(web, 0, k, w, h);
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (!full && e.getActionMasked() == MotionEvent.ACTION_DOWN
                && (e.getY() > bar() * 1.15f || e.getX() < getWidth() - 2 * icon())) return false;      // the dashboard handles it
        return super.dispatchTouchEvent(e);
    }

    @Override public boolean onTouchEvent(MotionEvent e) { return true; }

    /** A small line icon: x = close, s = back to the tile, p = pause, r = play. */
    private final class Icon extends View {
        char shape;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Icon(Context c, String name, OnClickListener l) {
            super(c);
            setContentDescription(name);
            setOnClickListener(v -> { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); l.onClick(v); });
        }

        @Override
        protected void onDraw(Canvas c) {
            float x = getWidth() / 2f, y = getHeight() / 2f, a = Math.min(8 * dp, getHeight() * 0.17f + 1.2f * dp);
            paint.setColor(isPressed() ? 0xFF38BDF8 : 0xFFE6EAF2);
            paint.setStrokeWidth(2 * dp);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(shape == 'r' ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
            path.rewind();
            if (shape == 'x') { path.moveTo(x - a, y - a); path.lineTo(x + a, y + a); path.moveTo(x + a, y - a); path.lineTo(x - a, y + a); }
            else if (shape == 'p') { path.moveTo(x - a * 0.5f, y - a); path.lineTo(x - a * 0.5f, y + a); path.moveTo(x + a * 0.5f, y - a); path.lineTo(x + a * 0.5f, y + a); }
            else if (shape == 'r') { path.moveTo(x - a * 0.6f, y - a * 0.9f); path.lineTo(x + a * 0.8f, y); path.lineTo(x - a * 0.6f, y + a * 0.9f); path.close(); }
            else {                                              // two corners pointing inwards
                float g = 2.5f * dp, q = a * 1.25f;
                path.moveTo(x + q, y - g); path.lineTo(x + g, y - g); path.lineTo(x + g, y - q);
                path.moveTo(x - q, y + g); path.lineTo(x - g, y + g); path.lineTo(x - g, y + q);
            }
            c.drawPath(path, paint);
        }

        @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }
    }
}

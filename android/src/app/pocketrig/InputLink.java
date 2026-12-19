package app.pocketrig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** One TCP connection to the agent's input port; mouse moves are merged so a slow link never lags behind. */
class InputLink {
    static final int PORT = 28262;

    interface HostSource { String host(); String token(); }

    private final HostSource src;
    private final LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
    private static final String MOVE = "\u0000m", SCROLL = "\u0000w", POINT = "\u0000p";
    private float mx, my, wx, wy, px, py;       // pending, merged
    private boolean hasPoint;
    private volatile boolean running;
    private volatile boolean connected;
    private Thread thread;

    InputLink(HostSource src) { this.src = src; }

    boolean connected() { return connected; }

    synchronized void start() {
        if (running) return;
        running = true;
        q.clear();
        thread = new Thread(this::loop, "input");
        thread.start();
    }

    synchronized void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        thread = null;
    }

    void move(float dx, float dy) {
        synchronized (this) { mx += dx; my += dy; }
        q.offer(MOVE);
    }

    void scroll(float dx, float dy) {
        synchronized (this) { wx += dx; wy += dy; }
        q.offer(SCROLL);
    }

    /** Absolute cursor position as fractions of the laptop screen; only the newest one is kept. */
    void point(float fx, float fy) {
        synchronized (this) { px = fx; py = fy; hasPoint = true; }
        q.offer(POINT);
    }

    void button(String b, String what) { q.offer(json("b", new JSONArray().put(b).put(what))); }
    void text(String t) { q.offer(json("t", t)); }
    void key(String k) { q.offer(json("k", k)); }

    private static String json(String k, Object v) {
        try { return new JSONObject().put(k, v).toString(); } catch (Exception e) { return "{}"; }
    }

    private String takeMerged(String marker) {
        int ix, iy;
        synchronized (this) {
            if (marker == POINT) {
                if (!hasPoint) return null;
                hasPoint = false;
                return String.format(java.util.Locale.US, "{\"p\":[%.5f,%.5f]}", px, py);
            }
            if (marker == MOVE) {
                ix = (int) mx; iy = (int) my;          // keep the fraction for next time
                mx -= ix; my -= iy;
                if (ix == 0 && iy == 0) return null;
                return "{\"m\":[" + ix + "," + iy + "]}";
            } else {
                ix = (int) wx; iy = (int) wy;
                wx -= ix; wy -= iy;
                if (ix == 0 && iy == 0) return null;
                return "{\"w\":[" + ix + "," + iy + "]}";
            }
        }
    }

    private void loop() {
        while (running) {
            String host = src.host(), token = src.token();
            if (host == null || token == null) { connected = false; sleep(1000); continue; }
            try (Socket s = new Socket()) {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(host, PORT), 1500);
                s.setSoTimeout(3000);
                OutputStream out = s.getOutputStream();
                out.write(("AUTH " + token + "\n").getBytes("UTF-8"));
                out.flush();
                String ok = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine();
                if (!"OK".equals(ok)) { connected = false; sleep(3000); continue; }
                connected = true;
                q.clear();                               // drop stale input from before the connection
                while (running && host.equals(src.host())) {
                    String m = q.poll(3, TimeUnit.SECONDS);
                    String line;
                    if (m == null) line = "{}";              // keep-alive
                    else if (m == MOVE || m == SCROLL || m == POINT) line = takeMerged(m);
                    else line = m;
                    if (line == null) continue;
                    out.write((line + "\n").getBytes("UTF-8"));
                    out.flush();
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                connected = false;
                sleep(1000);
            }
        }
        connected = false;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}

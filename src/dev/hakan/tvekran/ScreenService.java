package dev.hakan.tvekran;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Serves the current screen as JPEG over HTTP, using the accessibility screenshot API (no consent dialog). */
public class ScreenService extends AccessibilityService {
    private static final String TAG = "TvEkran";
    private static final int PORT = 8085;
    private static final int JPEG_QUALITY = 80;
    private static final long CAPTURE_TIMEOUT_MS = 5000;
    private static final long MIN_INTERVAL_MS = 1100;
    private static final int MAX_HEADER_BYTES = 16384;

    private final ExecutorService callbackExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService clientPool = Executors.newFixedThreadPool(2);
    private final Object captureLock = new Object();
    private volatile ServerSocket server;
    private byte[] lastJpeg;
    private long lastCaptureAt;

    @Override
    protected void onServiceConnected() {
        Thread t = new Thread(this::serve, "tvekran-http");
        t.setDaemon(true);
        t.start();
    }

    private void serve() {
        try (ServerSocket s = new ServerSocket(PORT)) {
            server = s;
            Log.i(TAG, "listening on " + PORT);
            while (!s.isClosed()) {
                Socket c = s.accept();
                clientPool.execute(() -> handle(c));
            }
        } catch (IOException e) {
            Log.w(TAG, "server.failed", e);
        }
    }

    private void handle(Socket c) {
        try (Socket sock = c; InputStream in = sock.getInputStream(); OutputStream out = sock.getOutputStream()) {
            sock.setSoTimeout(10000);
            String path = readRequestPath(in);
            if (path.startsWith("/screen.jpg")) {
                byte[] jpeg = capture();
                if (jpeg == null) {
                    respond(out, "503 Service Unavailable", "text/plain", "capture failed".getBytes(StandardCharsets.UTF_8));
                } else {
                    respond(out, "200 OK", "image/jpeg", jpeg);
                }
            } else if (path.startsWith("/click")) {
                String result = clickText(path);
                respond(out, result.startsWith("ok") ? "200 OK" : "404 Not Found", "text/plain",
                        result.getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/tap")) {
                String result = tap(path);
                respond(out, result.equals("ok") ? "200 OK" : "400 Bad Request", "text/plain",
                        result.getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/health")) {
                respond(out, "200 OK", "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
            } else {
                respond(out, "404 Not Found", "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
            sock.shutdownOutput();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "client.failed", e);
        }
    }

    private static String readRequestPath(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            if (b != '\r') line.append((char) b);
            if (line.length() > 2048) break;
        }
        consumeHeaders(in);
        String[] parts = line.toString().split(" ");
        return parts.length >= 2 ? parts[1] : "";
    }

    /** Reads the rest of the request up to the blank line; closing with unread bytes makes the kernel send RST. */
    private static void consumeHeaders(InputStream in) throws IOException {
        int lineLength = 0;
        int total = 0;
        int b;
        while ((b = in.read()) != -1 && total++ < MAX_HEADER_BYTES) {
            if (b == '\n') {
                if (lineLength == 0) return;
                lineLength = 0;
            } else if (b != '\r') {
                lineLength++;
            }
        }
    }

    private static void respond(OutputStream out, String status, String type, byte[] body) throws IOException {
        String head = "HTTP/1.0 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    /** Takes a fresh screenshot; the platform allows one per second, so a request inside that window reuses the last frame. A failed capture returns null, never a stale frame. */
    /**
     * "/click?text=Türkçe%20Dublaj[&n=2]": finds the n-th visible node (default 1) whose text or content description
     * contains the text (case-insensitive), then clicks it or its nearest clickable ancestor. Works where injected
     * touch gestures are cancelled (TV boxes have no touch screen).
     */
    private String clickText(String path) {
        int q = path.indexOf('?');
        if (q < 0) return "text required";
        String text = null;
        int nth = 1;
        for (String kv : path.substring(q + 1).split("&")) {
            String[] p = kv.split("=", 2);
            if (p.length != 2) continue;
            try {
                String v = java.net.URLDecoder.decode(p[1], "UTF-8");
                if (p[0].equals("text")) text = v;
                if (p[0].equals("n") && v.matches("\\d{1,3}")) nth = Integer.parseInt(v);
            } catch (java.io.UnsupportedEncodingException e) { return "bad encoding"; }
        }
        if (text == null || text.isEmpty()) return "text required";
        String needle = text.toLowerCase(java.util.Locale.ROOT);
        java.util.List<android.view.accessibility.AccessibilityNodeInfo> hits = new java.util.ArrayList<>();
        for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
            android.view.accessibility.AccessibilityNodeInfo root = w.getRoot();
            if (root != null) collect(root, needle, hits);
        }
        if (hits.size() < nth) return "not found (" + hits.size() + " match)";
        android.view.accessibility.AccessibilityNodeInfo node = hits.get(nth - 1);
        for (android.view.accessibility.AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
            if (n.isClickable() && n.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                return "ok " + hits.size() + " match";
            }
        }
        return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                ? "ok " + hits.size() + " match" : "click refused";
    }

    private static final int MAX_DEPTH = 60;

    private void collect(android.view.accessibility.AccessibilityNodeInfo n, String needle,
                         java.util.List<android.view.accessibility.AccessibilityNodeInfo> hits) {
        collect(n, needle, hits, 0);
    }

    private void collect(android.view.accessibility.AccessibilityNodeInfo n, String needle,
                         java.util.List<android.view.accessibility.AccessibilityNodeInfo> hits, int depth) {
        if (n == null || depth > MAX_DEPTH) return;
        CharSequence t = n.getText(), d = n.getContentDescription();
        boolean match = (t != null && t.toString().toLowerCase(java.util.Locale.ROOT).contains(needle))
                || (d != null && d.toString().toLowerCase(java.util.Locale.ROOT).contains(needle));
        if (match && n.isVisibleToUser()) hits.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), needle, hits, depth + 1);
    }

    private static final int MAX_COORD = 10000;
    private static final long TAP_MS = 60;

    /** "/tap?x=460&y=900" in screen pixels; performs a single tap through the accessibility gesture API. */
    private String tap(String path) {
        int q = path.indexOf('?');
        if (q < 0) return "x and y required";
        int x = -1, y = -1;
        for (String kv : path.substring(q + 1).split("&")) {
            String[] p = kv.split("=", 2);
            if (p.length != 2 || !p[1].matches("\\d{1,5}")) continue;
            if (p[0].equals("x")) x = Integer.parseInt(p[1]);
            if (p[0].equals("y")) y = Integer.parseInt(p[1]);
        }
        if (x < 0 || y < 0 || x > MAX_COORD || y > MAX_COORD) return "x and y required";
        android.graphics.Path stroke = new android.graphics.Path();
        stroke.moveTo(x, y);
        android.accessibilityservice.GestureDescription gesture = new android.accessibilityservice.GestureDescription.Builder()
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(stroke, 0, TAP_MS))
                .build();
        CountDownLatch done = new CountDownLatch(1);
        boolean[] ok = {false};
        boolean sent = dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(android.accessibilityservice.GestureDescription g) { ok[0] = true; done.countDown(); }
            @Override public void onCancelled(android.accessibilityservice.GestureDescription g) { done.countDown(); }
        }, null);
        if (!sent) return "dispatch refused";
        try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return ok[0] ? "ok" : "gesture cancelled";
    }

    private byte[] capture() {
        synchronized (captureLock) {
            long now = System.currentTimeMillis();
            if (lastJpeg != null && now - lastCaptureAt < MIN_INTERVAL_MS) return lastJpeg;
            final byte[][] result = new byte[1][];
            final CountDownLatch done = new CountDownLatch(1);
            takeScreenshot(Display.DEFAULT_DISPLAY, callbackExecutor, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult shot) {
                    try (HardwareBuffer hb = shot.getHardwareBuffer()) {
                        ColorSpace cs = shot.getColorSpace();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                        if (hw != null) {
                            Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                            hw.recycle();
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            sw.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos);
                            sw.recycle();
                            result[0] = bos.toByteArray();
                        }
                    } catch (RuntimeException e) {
                        Log.w(TAG, "encode.failed", e);
                    }
                    done.countDown();
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.w(TAG, "screenshot.failed code=" + errorCode);
                    done.countDown();
                }
            });
            try {
                done.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (result[0] != null) {
                lastJpeg = result[0];
                lastCaptureAt = System.currentTimeMillis();
                return lastJpeg;
            }
            return null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        ServerSocket s = server;
        if (s != null) {
            try { s.close(); } catch (IOException e) { Log.w(TAG, "close.failed", e); }
        }
        clientPool.shutdownNow();
        callbackExecutor.shutdownNow();
        super.onDestroy();
    }
}

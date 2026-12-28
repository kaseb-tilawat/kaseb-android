package com.kaseb.tilawat;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Full offline app: all 114 surahs (Opus mono, ~16 kbps) live inside assets/audio.
 *
 * The page is served over a virtual origin (https://appassets.androidplatform.net/) instead of
 * file:///android_asset/. Media served from android_asset is not seekable, so Chromium cannot
 * read the Ogg duration and only plays the first buffered chunk before restarting. Here every
 * asset is answered from the APK with a real Content-Length and full HTTP Range support
 * (206 Partial Content), which gives the audio element proper seeking and duration.
 *
 * No network is used: every request is intercepted inside the app.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String PAGE_URL = "https://" + HOST + "/assets/index.html";

    private WebView web;
    private String bundledJson = "[]";
    private String apkPath;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        bundledJson = listBundledSurahs();
        apkPath = getApplicationInfo().sourceDir;

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setBackgroundColor(0xFFF6F4EE);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request == null ? null : request.getUrl();
                if (url != null && HOST.equals(url.getHost())) {
                    return serveAsset(url.getPath(), request.getMethod(), request.getRequestHeaders());
                }
                return null;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidApp");

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.loadUrl(PAGE_URL);
    }

    private String listBundledSurahs() {
        List<Integer> nums = new ArrayList<>();
        try {
            String[] files = getAssets().list("audio");
            if (files != null) {
                for (String f : files) {
                    if (f.endsWith(".ogg") || f.endsWith(".mp3")) {
                        String base = f.substring(0, f.lastIndexOf('.'));
                        try { nums.add(Integer.parseInt(base)); } catch (NumberFormatException ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        Collections.sort(nums);
        return new JSONArray(nums).toString();
    }

    public class Bridge {
        @JavascriptInterface
        public String bundled() { return bundledJson; }
    }

    /** Answers a request for /assets/<path> straight from the APK, with Range support. */
    private WebResourceResponse serveAsset(String path, String method, Map<String, String> headers) {
        if (path == null) return notFound();
        String rel = path.startsWith("/") ? path.substring(1) : path;
        if (rel.startsWith("assets/")) rel = rel.substring("assets/".length());
        if (rel.isEmpty() || rel.contains("..")) return notFound();

        String mime = mimeOf(rel);
        String range = null;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if ("range".equalsIgnoreCase(e.getKey())) range = e.getValue();
            }
        }

        long start = 0;
        long total = -1;
        AssetFileDescriptor afd = null;
        try {
            afd = getAssets().openFd(rel);
            start = afd.getStartOffset();
            total = afd.getLength();
        } catch (Exception e) {
            total = -1;
        } finally {
            if (afd != null) {
                try { afd.close(); } catch (IOException ignored) {}
            }
        }

        try {
            if (total <= 0) {
                // Not a stored asset (or not found): stream it whole, no seeking.
                InputStream in = getAssets().open(rel);
                Map<String, String> h = baseHeaders(mime);
                return new WebResourceResponse(mime, encodingOf(mime), 200, "OK", h, in);
            }

            long from = 0;
            long to = total - 1;
            int status = 200;
            String reason = "OK";
            Map<String, String> h = baseHeaders(mime);
            h.put("Accept-Ranges", "bytes");

            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring("bytes=".length()).split(",")[0].trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.isEmpty() && !b.isEmpty()) {
                        from = total - Long.parseLong(b);
                        to = total - 1;
                    } else if (!a.isEmpty()) {
                        from = Long.parseLong(a);
                        if (!b.isEmpty()) to = Long.parseLong(b);
                    }
                    if (from < 0) from = 0;
                    if (to > total - 1) to = total - 1;
                    if (from > to || from >= total) {
                        Map<String, String> h416 = baseHeaders(mime);
                        h416.put("Content-Range", "bytes */" + total);
                        h416.put("Content-Length", "0");
                        return new WebResourceResponse(mime, encodingOf(mime), 416,
                                "Range Not Satisfiable", h416, new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    status = 206;
                    reason = "Partial Content";
                    h.put("Content-Range", "bytes " + from + "-" + to + "/" + total);
                }
            }

            long len = to - from + 1;
            h.put("Content-Length", String.valueOf(len));

            if ("HEAD".equalsIgnoreCase(method)) {
                return new WebResourceResponse(mime, encodingOf(mime), status, reason, h,
                        new java.io.ByteArrayInputStream(new byte[0]));
            }

            FileInputStream fis = new FileInputStream(apkPath);
            fis.getChannel().position(start + from);
            InputStream in = new BoundedStream(fis, len);
            return new WebResourceResponse(mime, encodingOf(mime), status, reason, h, in);
        } catch (Exception e) {
            return notFound();
        }
    }

    private Map<String, String> baseHeaders(String mime) {
        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", mime);
        h.put("Cache-Control", "no-store");
        return h;
    }

    private WebResourceResponse notFound() {
        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", "text/plain");
        h.put("Content-Length", "0");
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h,
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    private static String encodingOf(String mime) {
        if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json")) return "utf-8";
        return null;
    }

    private static String mimeOf(String rel) {
        String p = rel.toLowerCase(Locale.US);
        if (p.endsWith(".ogg") || p.endsWith(".opus")) return "audio/ogg";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".ttf")) return "font/ttf";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    /** Reads at most {@code left} bytes from the underlying stream. */
    private static final class BoundedStream extends InputStream {
        private final InputStream in;
        private long left;

        BoundedStream(InputStream in, long limit) {
            this.in = in;
            this.left = limit;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(buf, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long k = in.skip(Math.min(n, left));
            if (k > 0) left -= k;
            return k;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), left);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}

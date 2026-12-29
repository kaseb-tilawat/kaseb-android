package com.kaseb.tilawat;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/**
 * The UI: the HTML page in assets, driven by the player that lives in {@link PlayerService}.
 * Keeping the MediaPlayer in a foreground service is what lets a surah keep playing with the
 * screen off or the app in the background, and gives the notification and lock screen their
 * controls. Everything stays offline: no INTERNET permission anywhere.
 */
public class MainActivity extends Activity {

    private WebView web;
    private PlayerService player;
    private boolean bound = false;
    private boolean pageLoaded = false;
    private String pendingNames = null;
    private int lastEnded = 0;
    private int lastError = 0;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            player = ((PlayerService.Local) service).get();
            bound = true;
            if (pendingNames != null) {
                player.setNames(pendingNames);
                pendingNames = null;
            }
            loadPage();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            player = null;
            bound = false;
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (player != null) {
                String st = player.state();
                int ended = readInt(st, "endedSeq");
                int error = readInt(st, "errorSeq");
                if (ended > lastEnded) {
                    lastEnded = ended;
                    notifyPage("__nativeEnded");
                }
                if (error > lastError) {
                    lastError = error;
                    notifyPage("__nativeError");
                }
            }
            ui.postDelayed(this, 400);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent svc = new Intent(this, PlayerService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
        bindService(svc, conn, Context.BIND_AUTO_CREATE);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setBackgroundColor(0xFFF6F4EE);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "AndroidApp");

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // The page asks the service for the surah list, so wait for the binding; this timer is
        // only a fallback in case the bind callback never comes.
        ui.postDelayed(new Runnable() {
            @Override public void run() { loadPage(); }
        }, 1500);

        ui.post(ticker);
    }

    private void loadPage() {
        if (pageLoaded || web == null) return;
        pageLoaded = true;
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (bound) {
            try { unbindService(conn); } catch (Exception ignored) {}
            bound = false;
        }
        // Playback belongs to the service, so it keeps going when this screen goes away.
        super.onDestroy();
    }

    private static int readInt(String json, String key) {
        try {
            return new JSONObject(json).optInt(key, 0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** Called from the page. Runs on a WebView bridge thread, so it hops to the UI thread. */
    public class Bridge {

        @JavascriptInterface
        public String bundled() {
            return player == null ? "[]" : player.bundled();
        }

        @JavascriptInterface
        public void setNames(String json) {
            if (player == null) pendingNames = json;
            else player.setNames(json);
        }

        @JavascriptInterface
        public void open(final int n) {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.open(n); }
            });
        }

        @JavascriptInterface
        public void play() {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.play(); }
            });
        }

        @JavascriptInterface
        public void pause() {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.pause(); }
            });
        }

        @JavascriptInterface
        public void seekTo(final int ms) {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.seekTo(ms); }
            });
        }

        @JavascriptInterface
        public void next() {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.next(); }
            });
        }

        @JavascriptInterface
        public void prev() {
            ui.post(new Runnable() {
                @Override public void run() { if (player != null) player.prev(); }
            });
        }

        @JavascriptInterface
        public String state() {
            return player == null
                    ? "{\"pos\":0,\"dur\":0,\"playing\":false,\"preparing\":false,\"err\":\"\",\"file\":\"\",\"n\":0,\"endedSeq\":0,\"errorSeq\":0}"
                    : player.state();
        }
    }

    private void notifyPage(final String fn) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (web != null) {
                    web.evaluateJavascript("window." + fn + "&&window." + fn + "()", null);
                }
            }
        });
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

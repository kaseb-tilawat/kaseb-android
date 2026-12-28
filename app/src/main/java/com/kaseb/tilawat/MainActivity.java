package com.kaseb.tilawat;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Full offline app: all 114 surahs (Opus mono, ~16 kbps) live inside assets/audio.
 *
 * The list/search UI is the HTML page in assets/index.html, but audio is NOT played by the
 * WebView's media element: the WebView cannot seek inside an asset stream, which made the
 * duration wrong and restarted playback. Playback is done by Android's own MediaPlayer,
 * opening each surah through AssetFileDescriptor (a real seekable file descriptor inside the
 * APK), and the page drives it through the AndroidApp JavascriptInterface.
 *
 * No network is used anywhere in the app.
 */
public class MainActivity extends Activity {

    private WebView web;
    private String bundledJson = "[]";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private MediaPlayer mp;
    private volatile int posMs = 0;
    private volatile int durMs = 0;
    private volatile boolean playing = false;
    private boolean pendingPlay = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (mp != null) {
                try {
                    posMs = mp.getCurrentPosition();
                    durMs = mp.getDuration();
                    playing = mp.isPlaying();
                } catch (Exception ignored) {}
            }
            ui.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        bundledJson = listBundledSurahs();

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
        web.loadUrl("file:///android_asset/index.html");

        ui.post(ticker);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        releasePlayer();
        super.onDestroy();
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

    /** Called from the page. Methods run on a WebView bridge thread, so they hop to the UI thread. */
    public class Bridge {

        @JavascriptInterface
        public String bundled() {
            return bundledJson;
        }

        @JavascriptInterface
        public void open(final int n) {
            pendingPlay = false;
            ui.post(new Runnable() {
                @Override public void run() { openInternal(n); }
            });
        }

        @JavascriptInterface
        public void play() {
            pendingPlay = true;
            ui.post(new Runnable() {
                @Override public void run() {
                    if (mp == null) return;
                    try {
                        if (!mp.isPlaying()) mp.start();
                        playing = true;
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void pause() {
            pendingPlay = false;
            ui.post(new Runnable() {
                @Override public void run() {
                    if (mp == null) return;
                    try {
                        if (mp.isPlaying()) mp.pause();
                        playing = false;
                        posMs = mp.getCurrentPosition();
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void seekTo(final int ms) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (mp == null) return;
                    try {
                        mp.seekTo(Math.max(0, Math.min(ms, durMs > 0 ? durMs : ms)));
                        posMs = ms;
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public String state() {
            return "{\"pos\":" + posMs + ",\"dur\":" + durMs + ",\"playing\":" + playing + "}";
        }
    }

    private void openInternal(int n) {
        releasePlayer();
        AssetFileDescriptor afd = null;
        try {
            afd = getAssets().openFd(String.format(Locale.US, "audio/%03d.ogg", n));
        } catch (IOException e) {
            try {
                afd = getAssets().openFd("audio/" + n + ".ogg");
            } catch (IOException e2) {
                notifyPage("__nativeError");
                return;
            }
        }
        try {
            MediaPlayer player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            player.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    durMs = m.getDuration();
                    posMs = 0;
                    if (pendingPlay) {
                        try { m.start(); playing = true; } catch (Exception ignored) {}
                    }
                }
            });
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) {
                    playing = false;
                    posMs = durMs;
                    notifyPage("__nativeEnded");
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    playing = false;
                    notifyPage("__nativeError");
                    return true;
                }
            });
            mp = player;
            posMs = 0;
            durMs = 0;
            player.prepareAsync();
        } catch (Exception e) {
            notifyPage("__nativeError");
        } finally {
            try { afd.close(); } catch (IOException ignored) {}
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

    private void releasePlayer() {
        if (mp != null) {
            try { mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
            mp = null;
        }
        playing = false;
        posMs = 0;
        durMs = 0;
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

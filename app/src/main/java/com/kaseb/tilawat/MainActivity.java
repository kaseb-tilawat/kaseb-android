package com.kaseb.tilawat;

import android.app.Activity;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Full offline app: all 114 surahs (Opus mono, ~16 kbps) live inside assets/audio.
 *
 * The list/search UI is the HTML page in assets/index.html. Audio is played by Android's own
 * MediaPlayer from a real file on disk: the first time a surah is played it is copied out of
 * the APK into filesDir/audio, then opened by path. Playing from a plain file avoids the
 * seek/offset problems that asset streams (and AssetFileDescriptor on big files) have, and the
 * page drives it through the AndroidApp JavascriptInterface.
 *
 * No network is used anywhere in the app.
 */
public class MainActivity extends Activity {

    private static final int KEEP_FILES = 6;

    private WebView web;
    private String bundledJson = "[]";
    private final Map<Integer, String> assetNames = new HashMap<>();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private MediaPlayer mp;
    private volatile int posMs = 0;
    private volatile int durMs = 0;
    private volatile boolean playing = false;
    private volatile boolean preparing = false;
    private volatile String currentName = "";
    private volatile String errInfo = "";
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
                    int dot = f.lastIndexOf('.');
                    if (dot <= 0) continue;
                    String ext = f.substring(dot).toLowerCase(Locale.US);
                    if (!(ext.equals(".ogg") || ext.equals(".mp3") || ext.equals(".m4a")
                            || ext.equals(".webm") || ext.equals(".aac") || ext.equals(".opus"))) continue;
                    String base = f.substring(0, dot);
                    try {
                        int n = Integer.parseInt(base);
                        nums.add(n);
                        assetNames.put(n, f);
                    } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Exception ignored) {}
        Collections.sort(nums);
        return new JSONArray(nums).toString();
    }

    /** Called from the page. Runs on a WebView bridge thread, so it hops to the UI thread. */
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
            String f = currentName == null ? "" : currentName;
            return "{\"pos\":" + posMs + ",\"dur\":" + durMs + ",\"playing\":" + playing
                    + ",\"preparing\":" + preparing + ",\"err\":\"" + errInfo + "\""
                    + ",\"file\":\"" + f + "\"}";
        }
    }

    private void openInternal(int n) {
        releasePlayer();
        errInfo = "";
        final String name = assetNames.get(n);
        currentName = name == null ? "" : name;
        if (name == null) {
            fail(-2, n);
            return;
        }
        preparing = true;
        posMs = 0;
        durMs = 0;

        final File dir = new File(getFilesDir(), "audio");
        final File target = new File(dir, name);

        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = true;
                try {
                    if (!dir.exists()) dir.mkdirs();
                    if (!target.exists() || target.length() == 0) {
                        InputStream in = getAssets().open("audio/" + name);
                        FileOutputStream out = new FileOutputStream(target);
                        byte[] buf = new byte[64 * 1024];
                        int r;
                        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                        out.flush();
                        out.close();
                        in.close();
                    }
                    target.setLastModified(System.currentTimeMillis());
                    pruneCache(dir, target);
                } catch (Exception e) {
                    ok = false;
                }
                final boolean ready = ok;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (ready) prepareFile(target);
                        else fail(-3, 0);
                    }
                });
            }
        }).start();
    }

    private void prepareFile(File file) {
        preparing = false;
        try {
            MediaPlayer player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            player.setDataSource(file.getAbsolutePath());
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    durMs = m.getDuration();
                    posMs = 0;
                    errInfo = "";
                    notifyPage("__nativeClearError");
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
                    if (m != mp) return true;                 // a player we already replaced
                    boolean stillPlaying = false;
                    try { stillPlaying = m.isPlaying(); } catch (Exception ignored) {}
                    if (stillPlaying || playing) {            // audio is fine: not a real failure
                        errInfo = "";
                        return true;
                    }
                    fail(what, extra);
                    return true;
                }
            });
            mp = player;
            player.prepareAsync();
        } catch (Exception e) {
            fail(-4, 0);
        }
    }

    private void fail(int what, int extra) {
        preparing = false;
        boolean stillPlaying = false;
        try { stillPlaying = mp != null && mp.isPlaying(); } catch (Exception ignored) {}
        if (stillPlaying || playing) return;   // the audio is still running: show nothing
        playing = false;
        errInfo = what + "/" + extra;
        notifyPage("__nativeError");
    }

    /** Keeps only the most recently used surah files so the app does not hold a second copy of everything. */
    private void pruneCache(File dir, File keep) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= KEEP_FILES) return;
        List<File> list = new ArrayList<>(Arrays.asList(files));
        Collections.sort(list, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (int i = KEEP_FILES; i < list.size(); i++) {
            File f = list.get(i);
            if (!f.equals(keep)) f.delete();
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
            MediaPlayer old = mp;
            mp = null;
            // Detach first: on some devices reset()/release() reports a spurious onError,
            // which used to show a red banner while the next surah was playing fine.
            try { old.setOnPreparedListener(null); } catch (Exception ignored) {}
            try { old.setOnCompletionListener(null); } catch (Exception ignored) {}
            try { old.setOnErrorListener(null); } catch (Exception ignored) {}
            try { old.reset(); } catch (Exception ignored) {}
            try { old.release(); } catch (Exception ignored) {}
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

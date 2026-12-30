package com.kaseb.tilawat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Owns the MediaPlayer so playback keeps going while the app is in the background or the
 * screen is off, and so the notification and the lock screen can control it.
 *
 * Everything stays offline: audio comes from assets/audio inside the APK, copied once to
 * filesDir and played from that real path (the only way MediaPlayer seeks reliably here).
 */
public class PlayerService extends Service {

    public static final String ACTION_TOGGLE = "com.kaseb.tilawat.TOGGLE";
    public static final String ACTION_NEXT = "com.kaseb.tilawat.NEXT";
    public static final String ACTION_PREV = "com.kaseb.tilawat.PREV";

    private static final String CHANNEL_ID = "kaseb-playback";
    private static final int NOTIF_ID = 42;
    private static final int KEEP_FILES = 6;

    public class Local extends Binder {
        public PlayerService get() {
            return PlayerService.this;
        }
    }

    private final Local binder = new Local();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private MediaPlayer mp;
    private volatile int posMs = 0;
    private volatile int durMs = 0;
    private volatile boolean playing = false;
    private volatile boolean preparing = false;
    private volatile String errInfo = "";
    private volatile int currentN = 0;
    private volatile int endedSeq = 0;
    private volatile int errorSeq = 0;
    private boolean pendingPlay = false;

    private final Map<Integer, String> assetNames = new HashMap<>();
    private final List<Integer> order = new ArrayList<>();
    private final Map<Integer, String> names = new HashMap<>();

    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean resumeOnFocusGain = false;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (mp != null) {
                try {
                    posMs = mp.getCurrentPosition();
                    durMs = mp.getDuration();
                    playing = mp.isPlaying();
                } catch (Exception ignored) {}
            }
            ui.postDelayed(this, 500);
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                resumeOnFocusGain = false;
                if (playing) pause();
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                resumeOnFocusGain = playing;
                if (playing) pause();
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    play();
                }
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        listBundledSurahs();
        createChannel();
        setupSession();
        startForegroundCompat(buildNotification());
        ui.post(ticker);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_TOGGLE.equals(action)) {
            if (playing) pause(); else play();
        } else if (ACTION_NEXT.equals(action)) {
            step(1);
        } else if (ACTION_PREV.equals(action)) {
            step(-1);
        }
        startForegroundCompat(buildNotification());
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override public void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        releasePlayer();
        abandonFocus();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- listing

    private void listBundledSurahs() {
        try {
            String[] files = getAssets().list("audio");
            if (files == null) return;
            for (String f : files) {
                int dot = f.lastIndexOf('.');
                if (dot <= 0) continue;
                String ext = f.substring(dot).toLowerCase(Locale.US);
                if (!(ext.equals(".ogg") || ext.equals(".mp3") || ext.equals(".m4a")
                        || ext.equals(".webm") || ext.equals(".aac") || ext.equals(".opus"))) continue;
                try {
                    int n = Integer.parseInt(f.substring(0, dot));
                    assetNames.put(n, f);
                    order.add(n);
                } catch (NumberFormatException ignored) {}
            }
            Collections.sort(order);
        } catch (Exception ignored) {}
    }

    /** The page sends the Arabic surah names once so the notification can show them. */
    public void setNames(String json) {
        try {
            JSONObject o = new JSONObject(json);
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                try { names.put(Integer.parseInt(k), o.optString(k)); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    public String bundled() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < order.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(order.get(i));
        }
        return sb.append(']').toString();
    }

    private String nameOf(int n) {
        String s = names.get(n);
        return s == null || s.isEmpty() ? ("سورة " + n) : ("سورة " + s);
    }

    // ---------------------------------------------------------------- controls

    public void open(int n) {
        pendingPlay = false;
        openInternal(n);
    }

    public void play() {
        pendingPlay = true;
        if (mp == null) {
            if (currentN != 0) openInternal(currentN);
            return;
        }
        try {
            if (!mp.isPlaying()) {
                if (!requestFocus()) return;
                mp.start();
            }
            playing = true;
            updateState();
        } catch (Exception ignored) {}
    }

    public void pause() {
        pendingPlay = false;
        if (mp != null) {
            try {
                if (mp.isPlaying()) mp.pause();
                posMs = mp.getCurrentPosition();
            } catch (Exception ignored) {}
        }
        playing = false;
        updateState();
    }

    public void seekTo(int ms) {
        if (mp == null) return;
        try {
            mp.seekTo(Math.max(0, Math.min(ms, durMs > 0 ? durMs : ms)));
            posMs = ms;
            updateState();
        } catch (Exception ignored) {}
    }

    public void next() { step(1); }

    public void prev() { step(-1); }

    private void step(int dir) {
        if (order.isEmpty()) return;
        int idx = order.indexOf(currentN);
        if (idx < 0) idx = 0;
        int target = (idx + dir + order.size()) % order.size();
        open(order.get(target));
        pendingPlay = true;
        if (mp == null) play();
    }

    public String state() {
        String f = currentN == 0 ? "" : assetNames.get(currentN);
        if (f == null) f = "";
        return "{\"pos\":" + posMs + ",\"dur\":" + durMs + ",\"playing\":" + playing
                + ",\"preparing\":" + preparing + ",\"err\":\"" + errInfo + "\""
                + ",\"file\":\"" + f + "\",\"n\":" + currentN
                + ",\"endedSeq\":" + endedSeq + ",\"errorSeq\":" + errorSeq + "}";
    }

    // ---------------------------------------------------------------- playback

    private void openInternal(int n) {
        releasePlayer();
        errInfo = "";
        currentN = n;
        final String name = assetNames.get(n);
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
                    if (pendingPlay && requestFocus()) {
                        try { m.start(); playing = true; } catch (Exception ignored) {}
                    }
                    updateState();
                }
            });
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) {
                    playing = false;
                    posMs = durMs;
                    endedSeq++;
                    updateState();
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    if (m != mp) return true;
                    boolean stillPlaying = false;
                    try { stillPlaying = m.isPlaying(); } catch (Exception ignored) {}
                    if (stillPlaying || playing) {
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
        if (stillPlaying || playing) return;
        playing = false;
        errInfo = what + "/" + extra;
        errorSeq++;
        updateState();
    }

    private void releasePlayer() {
        if (mp != null) {
            MediaPlayer old = mp;
            mp = null;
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

    // ---------------------------------------------------------------- audio focus

    private boolean requestFocus() {
        if (audioManager == null) return true;
        int r;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .setWillPauseWhenDucked(true)
                        .build();
            }
            r = audioManager.requestAudioFocus(focusRequest);
        } else {
            r = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    // ---------------------------------------------------------------- session + notification

    private void setupSession() {
        session = new MediaSession(this, "kaseb-tilawat");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
        });
        session.setSessionActivity(openAppIntent());
        session.setActive(true);
        updateState();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
        // A channel keeps the importance it was created with, so one made by an older build has to
        // be removed and made again before the new importance applies on a phone that already has it.
        if (existing != null && existing.getImportance() > NotificationManager.IMPORTANCE_LOW) {
            nm.deleteNotificationChannel(CHANNEL_ID);
            existing = null;
        }
        if (existing != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "تشغيل التلاوات",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    /** The notification has to be posted as a media playback service on Android 10 and later. */
    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private PendingIntent serviceIntent(String action) {
        Intent i = new Intent(this, PlayerService.class);
        i.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, action.hashCode(), i, flags);
    }

    private Notification.Action action(int icon, String title, String action) {
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), title,
                serviceIntent(action)).build();
    }

    private PendingIntent openAppIntent() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, open, flags);
    }

    private Notification buildNotification() {
        PendingIntent content = openAppIntent();

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        b.setSmallIcon(R.drawable.ic_notif)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setShowWhen(false)
                .setContentTitle(currentN == 0 ? "تلاوات الشيخ أحمد كاسب" : nameOf(currentN))
                .setContentText("الشيخ أحمد كاسب")
                .setContentIntent(content)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(action(R.drawable.ic_prev, "السابق", ACTION_PREV))
                .addAction(action(playing ? R.drawable.ic_pause : R.drawable.ic_play,
                        playing ? "إيقاف" : "تشغيل", ACTION_TOGGLE))
                .addAction(action(R.drawable.ic_next, "التالي", ACTION_NEXT));

        if (Build.VERSION.SDK_INT >= 21) {
            Notification.MediaStyle style = new Notification.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 2);
            if (session != null) style.setMediaSession(session.getSessionToken());
            b.setStyle(style);
        }
        return b.build();
    }

    private void updateState() {
        if (session != null) {
            int st = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                    .setState(st, posMs, playing ? 1f : 0f)
                    .build());
            MediaMetadata.Builder md = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "الشيخ أحمد كاسب")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durMs);
            if (currentN != 0) md.putString(MediaMetadata.METADATA_KEY_TITLE, nameOf(currentN));
            session.setMetadata(md.build());
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
    }
}

package com.dilekci.scanner.ai.pro;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.view.Surface;

public class PlayerService extends Service {

    public static final int PLAY = 1;
    public static final int STOP = 2;
    public static final int PREVIEW = 3;
    public static final int RESULT = 4;

    private HandlerThread worker;
    private Handler handler;
    private Messenger messenger;
    private Messenger client;

    private MediaPlayer player;
    private Surface preview;

    private int token;
    private int generation;
    private boolean active;
    private boolean restartPending;
    private long playDeadline;
    private String errorDetail = "";
    private final Object timerTag = new Object();

    private volatile long deadline;
    private volatile boolean destroyed;

    private final Handler watchdog =
        new Handler(Looper.getMainLooper());

    private final Runnable guard = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;

            long limit = deadline;

            if (limit != 0 &&
                SystemClock.elapsedRealtime() >= limit) {

                if (Build.VERSION.SDK_INT >= 28 &&
                    (getPackageName() + ":player")
                    .equals(Application.getProcessName())) {

                    android.os.Process.killProcess(
                        android.os.Process.myPid());
                    return;
                }
            }

            watchdog.postDelayed(this, 500);
        }
    };

    private void arm(long milliseconds) {
        deadline = SystemClock.elapsedRealtime()
            + milliseconds;
    }

    private void disarm() {
        deadline = 0;
    }

    @Override
    public void onCreate() {
        super.onCreate();

        worker = new HandlerThread("DilekciPlayer");
        worker.start();

        handler = new Handler(
            worker.getLooper(), this::receive);

        messenger = new Messenger(handler);

        watchdog.post(guard);
    }

    private boolean receive(Message msg) {
        if (destroyed || restartPending) return true;

        switch (msg.what) {

            case PLAY:
                boolean clean = release();

                client = msg.replyTo;
                token = msg.arg1;
                if (!clean) {
                    active = true;
                    errorDetail = "SYSTEM: ReleaseFailure";
                    finish(generation, "error", 0, 0);
                    return true;
                }

                play(msg.getData());
                return true;

            case STOP:
                if (!release()) restartPlayerProcess();
                return true;

            case PREVIEW:
                changePreview(msg.getData());
                return true;

            default:
                return false;
        }
    }

    private void changePreview(Bundle data) {
        Surface old = preview;

        try {
            data.setClassLoader(
                Surface.class.getClassLoader());

            preview = data.getParcelable("surface");

            if (player != null) {
                arm(10000);

                player.setSurface(
                    preview != null && preview.isValid()
                        ? preview : null);
            }

        } catch (Exception e) {
            android.util.Log.w("DilekciPlayer", "Preview: " + e.getClass().getSimpleName());
        } finally {
            if (old != null && old != preview) {
                old.release();
            }

            if (active) {
                deadline = playDeadline;
            } else {
                disarm();
            }
        }
    }

    private void play(Bundle data) {

        final int g = ++generation;

        active = true;
        errorDetail = "";
        arm(65000);
        playDeadline = deadline;

        try {
            data.setClassLoader(
                Surface.class.getClassLoader());

            preview = data.getParcelable("surface");

            player = new MediaPlayer();

            player.setDataSource(
                this,
                Uri.parse(data.getString("url")));

            player.setVolume(0, 0);

            player.setWakeMode(
                this,
                PowerManager.PARTIAL_WAKE_LOCK);

            if (preview != null && preview.isValid()) {
                player.setSurface(preview);
            }

            player.setOnErrorListener((p, w, e) -> {
                if (!active || g != generation || p != player) return true;
                errorDetail = (w == MediaPlayer.MEDIA_ERROR_SERVER_DIED ? "SYSTEM: " : "") + "MediaPlayer what=" + w + " extra=" + e;
                finish(g, "error", 0, 0);
                return true;
            });

            player.setOnCompletionListener(p ->
                finish(g, "error", 0, 0));

            player.setOnPreparedListener(p -> {
                if (!active || g != generation || p != player) return;

                try {
                    p.start();
                    sample(g, 0, -1, 0);

                } catch (Exception e) {
                    errorDetail = (e instanceof IllegalStateException ? "SYSTEM: " : "") + e.getClass().getSimpleName();
                    finish(g, "error", 0, 0);
                }
            });

            player.prepareAsync();

            handler.postAtTime(() ->
                finish(g, "timeout", 0, 0), timerTag,
                SystemClock.uptimeMillis() + 60000);

        } catch (Exception e) {
            errorDetail = (e instanceof IllegalStateException ? "SYSTEM: " : "") + e.getClass().getSimpleName();
            finish(g, "error", 0, 0);
        }
    }

    private void sample(
            int g,
            int count,
            int last,
            int misses) {

        handler.postAtTime(() -> {

            if (!active ||
                g != generation ||
                player == null) return;

            try {
                int pos = player.getCurrentPosition();

                boolean moving =
                    player.isPlaying() &&
                    (last < 0 || pos > last);

                int bad = moving ? 0 : misses + 1;

                if (bad >= 3) {
                    finish(g, "stalled", 0, 0);
                    return;
                }

                int height = player.getVideoHeight();
                int width = player.getVideoWidth();

                if (count >= 3 &&
                    height > 0 &&
                    height < 720) {

                    finish(g, "low", width, height);
                    return;
                }

                if (count >= 14 &&
                    moving &&
                    height >= 720) {

                    finish(g, "ok", width, height);
                    return;
                }

                sample(
                    g,
                    moving ? count + 1 : 0,
                    pos,
                    bad);

            } catch (Exception e) {
                errorDetail = (e instanceof IllegalStateException ? "SYSTEM: " : "") + e.getClass().getSimpleName();
                finish(g, "error", 0, 0);
            }

        }, timerTag, SystemClock.uptimeMillis() + 2000);
    }

    private void finish(
            int g,
            String result,
            int width,
            int height) {

        if (!active || g != generation) return;

        active = false;
        boolean clean = release();
        if (!clean) {
            result = "error";
            errorDetail = "SYSTEM: ReleaseFailure";
        }

        Message reply =
            Message.obtain(null, RESULT);

        reply.arg1 = token;

        Bundle data = new Bundle();

        data.putString("result", result);
        data.putString("detail", errorDetail);
        if (!errorDetail.isEmpty()) android.util.Log.w("DilekciPlayer", errorDetail);
        data.putInt("width", width);
        data.putInt("height", height);

        reply.setData(data);

        try {
            if (client != null) {
                client.send(reply);
            }

        } catch (RemoteException ignored) {}
        finally { client = null; }
        if (errorDetail.startsWith("SYSTEM: ")) restartPlayerProcess();
    }

    private void restartPlayerProcess() {
        if (Build.VERSION.SDK_INT >= 28 &&
                (getPackageName() + ":player").equals(Application.getProcessName())) {
            restartPending = true;
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private boolean release() {
        boolean clean = true;

        active = false;
        generation++;
        handler.removeCallbacksAndMessages(timerTag);

        MediaPlayer old = player;
        player = null;

        arm(10000);

        try {
            if (old != null) {

                // release directly: listener cleanup must not prevent release.
                old.release();
            }

        } catch (Exception e) {
            clean = false;
            android.util.Log.w("DilekciPlayer", "Release: " + e.getClass().getSimpleName());
        } finally {

            if (preview != null) {
                try {
                    preview.release();
                } catch (Exception e) {
                    clean = false;
                    android.util.Log.w("DilekciPlayer", "Surface release: " + e.getClass().getSimpleName());
                }

                preview = null;
            }

            disarm();
        }
        return clean;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return messenger.getBinder();
    }

    @Override
    public void onDestroy() {

        handler.post(() -> {

            release();

            destroyed = true;

            watchdog.removeCallbacks(guard);

            worker.quitSafely();
        });

        super.onDestroy();
    }
}

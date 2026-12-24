package com.dilekci.scanner.ai.pro;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.view.Surface;
import android.view.PixelCopy;
import android.graphics.Bitmap;

public class PlayerService extends Service {

    public static final int PLAY = 1;
    public static final int STOP = 2;
    public static final int PREVIEW = 3;
    public static final int RESULT = 4;
    public static final int PHASE = 5; // Diagnostic only; no change to test results.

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
    private boolean frameRendered, buffering, windowStarted;
    private long stableSince, lastVisualChange;
    private int startPosition, lastPosition, frameCount, surfaceVersion;
    private int[] lastPixels;
    private static final long STABLE_MS = 60000L;
    private static final int PIXEL_COUNT = 24 * 16;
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

    // No URLs, video frames or account details are included in diagnostic messages.
    private void reportPhase(Messenger target, int requestToken, String phase) {
        if (target == null) return;
        try {
            Message message = Message.obtain(null, PHASE);
            message.arg1 = requestToken;
            Bundle detail = new Bundle();
            detail.putString("phase", phase);
            message.setData(detail);
            target.send(message);
        } catch (RemoteException | RuntimeException ignored) {
            // Diagnostics must never interrupt the normal test.
        }
    }

    private void reportPhase(String phase) {
        reportPhase(client, token, phase);
    }

    private boolean receive(Message msg) {
        if (destroyed || restartPending) return true;

        switch (msg.what) {

            case PLAY:
                reportPhase(msg.replyTo, msg.arg1, "Geçiş / önceki oynatıcı kapatılıyor");
                boolean clean = release();

                client = msg.replyTo;
                token = msg.arg1;
                if (!clean) {
                    active = true;
                    errorDetail = "SYSTEM: ReleaseFailure";
                    finish(generation, "error", 0, 0);
                    return true;
                }

                reportPhase("Bağlantı ve hazırlık");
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
        surfaceVersion++;
        if (active && windowStarted) {
            // A detached or replaced preview cannot prove continuous rendering.
            try {
                data.setClassLoader(Surface.class.getClassLoader());
                Surface incoming = data.getParcelable("surface");
                if (incoming != null && incoming != old) incoming.release();
            } catch (Exception ignored) {}
            reportPhase("Önizleme yüzeyi değişti");
            finish(generation, "unverified", 0, 0);
            return;
        }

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
        frameRendered = buffering = windowStarted = false;
        stableSince = lastVisualChange = 0L;
        startPosition = lastPosition = frameCount = 0;
        lastPixels = null;
        surfaceVersion++;
        arm(105000);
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

            player.setOnInfoListener((p, what, extra) -> {
                if (!active || g != generation || p != player) return false;
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) frameRendered = true;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    buffering = true;
                    if (windowStarted) finish(g, "stalled", 0, 0);
                }
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) buffering = false;
                return false;
            });

            player.setOnErrorListener((p, w, e) -> {
                if (!active || g != generation || p != player) return true;
                errorDetail = (w == MediaPlayer.MEDIA_ERROR_SERVER_DIED ? "SYSTEM: " : "") + "MediaPlayer what=" + w + " extra=" + e;
                finish(g, "error", 0, 0);
                return true;
            });

            player.setOnCompletionListener(p -> { if (p == player) finish(g, "error", 0, 0); });

            player.setOnPreparedListener(p -> {
                if (!active || g != generation || p != player) return;

                try {
                    reportPhase("İlk görüntü bekleniyor");
                    p.start();
                    sample(g);

                } catch (Exception e) {
                    errorDetail = (e instanceof IllegalStateException ? "SYSTEM: " : "") + e.getClass().getSimpleName();
                    finish(g, "error", 0, 0);
                }
            });

            player.prepareAsync();

            handler.postAtTime(() ->
                finish(g, frameRendered ? "unverified" : "timeout", 0, 0), timerTag,
                SystemClock.uptimeMillis() + 95000);

        } catch (Exception e) {
            errorDetail = (e instanceof IllegalStateException ? "SYSTEM: " : "") + e.getClass().getSimpleName();
            finish(g, "error", 0, 0);
        }
    }

    private void sample(int g) {
        handler.postAtTime(() -> {
            if (!active || g != generation || player == null) return;
            try {
                int pos = player.getCurrentPosition();
                int width = player.getVideoWidth(), height = player.getVideoHeight();
                if (!frameRendered || buffering || !player.isPlaying()) {
                    if (windowStarted) finish(g, "stalled", width, height);
                    else sample(g);
                    return;
                }
                if (height > 0 && height < 720) {
                    finish(g, "low", width, height);
                    return;
                }
                if (height < 720 || width <= 0) {
                    if (windowStarted) finish(g, "unverified", width, height);
                    else sample(g);
                    return;
                }
                if (Build.VERSION.SDK_INT < 24 || preview == null || !preview.isValid()) {
                    finish(g, "unverified", width, height);
                    return;
                }
                if (windowStarted && pos <= lastPosition) {
                    finish(g, "stalled", width, height);
                    return;
                }
                final Bitmap frame = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888);
                final int version = surfaceVersion;
                try {
                    PixelCopy.request(preview, frame, result -> {
                        try {
                            if (!active || g != generation) return;
                            if (version != surfaceVersion) { sample(g); return; }
                            if (result != PixelCopy.SUCCESS) {
                                finish(g, "unverified", width, height);
                                return;
                            }
                            int[] pixels = new int[PIXEL_COUNT];
                            frame.getPixels(pixels, 0, 24, 0, 0, 24, 16);
                            int bright = 0, changed = 0;
                            for (int i = 0; i < pixels.length; i++) {
                                int c = pixels[i];
                                int r = (c >> 16) & 255, gr = (c >> 8) & 255, bl = c & 255;
                                if (Math.max(r, Math.max(gr, bl)) > 24) bright++;
                                if (lastPixels != null) {
                                    int old = lastPixels[i];
                                    if (Math.abs(r - ((old >> 16) & 255))
                                            + Math.abs(gr - ((old >> 8) & 255))
                                            + Math.abs(bl - (old & 255)) > 30) changed++;
                                }
                            }
                            if (bright < PIXEL_COUNT / 20) {
                                finish(g, "unverified", width, height);
                                return;
                            }
                            long now = SystemClock.elapsedRealtime();
                            if (!windowStarted) {
                                reportPhase("60 sn kesintisiz görüntü testi");
                                windowStarted = true;
                                stableSince = lastVisualChange = now;
                                startPosition = pos;
                            } else if (changed >= PIXEL_COUNT / 25) {
                                lastVisualChange = now;
                            }
                            if (now - lastVisualChange >= 6000L) {
                                finish(g, "unverified", width, height);
                                return;
                            }
                            frameCount++;
                            lastPixels = pixels;
                            lastPosition = pos;
                            long elapsed = now - stableSince;
                            if (elapsed >= STABLE_MS && frameCount >= 25) {
                                if ((long)pos - startPosition < elapsed * 8 / 10) {
                                    finish(g, "stalled", width, height);
                                } else {
                                    finish(g, "strict_ok", width, height);
                                }
                                return;
                            }
                            sample(g);
                        } catch (RuntimeException ex) {
                            if (active && g == generation) finish(g, "unverified", width, height);
                        } finally {
                            frame.recycle();
                        }
                    }, handler);
                } catch (RuntimeException ex) {
                    frame.recycle();
                    finish(g, "unverified", width, height);
                }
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
        reportPhase("Test bitti / oynatıcı kapatılıyor");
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
        lastPixels = null;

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

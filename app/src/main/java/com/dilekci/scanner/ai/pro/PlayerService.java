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
    private int[] lastPixels, motionAnchorPixels;
    private int motionEvents, regionalMotionEvents, peakChangedPixels, peakActiveRegions;
    private static final long STABLE_MS = 60000L;
    // An identical picture may be intentional. Never turn it into a pass,
    // nor into a confirmed stream failure, based only on identical pixels.
    private static final class VisualGapGuard {
        static final int NORMAL = 0, WATCHING = 1, RECOVERED = 2;
        private long lastMotion;
        private boolean watching;
        void reset(long now) { lastMotion = now; watching = false; }
        int observe(long now, boolean moving) {
            boolean gap = watching || now - lastMotion >= 6000L;
            if (moving) {
                lastMotion = now;
                watching = false;
                return gap ? RECOVERED : NORMAL;
            }
            watching = gap;
            return gap ? WATCHING : NORMAL;
        }
        boolean isWatching() { return watching; }
    }
    private final VisualGapGuard visualGap = new VisualGapGuard();
    private boolean visualGapReported;
    private int gapRecoveries;
    private long lastMetricAt;
    private String frameMetricDetail = "kare sayacı henüz okunmadı";
    private int previousFrames = -1, previousDropped = -1;

    // Device-dependent telemetry only. Counters cannot prove a fresh Surface
    // buffer and must never grant a strict pass or determine a channel failure.
    private void sampleFrameMetrics(long now) {
        if (now - lastMetricAt < 3000L && lastMetricAt != 0L) return;
        lastMetricAt = now;
        if (Build.VERSION.SDK_INT < 26 || player == null) {
            frameMetricDetail = "kare sayacı desteklenmiyor";
            return;
        }
        try {
            PersistableBundle metrics = player.getMetrics();
            int frames = metrics == null ? -1 : metrics.getInt(MediaPlayer.MetricsConstants.FRAMES, -1);
            int dropped = metrics == null ? -1 : metrics.getInt(MediaPlayer.MetricsConstants.FRAMES_DROPPED, -1);
            if (frames < 0) {
                frameMetricDetail = "kare sayacı mevcut değil";
            } else {
                frameMetricDetail = "oynatılan kare: " + frames
                    + (previousFrames >= 0 && frames >= previousFrames
                        ? " (önceki ölçüme göre +" + (frames - previousFrames) + ")" : "")
                    + (dropped >= 0 ? " | atlanan kare: " + dropped : "")
                    + (previousDropped >= 0 && dropped >= previousDropped
                        ? " (+" + (dropped - previousDropped) + ")" : "");
            }
            previousFrames = frames;
            previousDropped = dropped;
        } catch (RuntimeException ignored) {
            frameMetricDetail = "kare sayacı okunamadı";
        }
    }
    private static final int MAX_STARTUP_RETRIES = 3;
    private static final long STARTUP_RETRY_LIMIT_MS = 30000L;
    private long startupStartedAt;
    private int startupRetries;
    // Bounded startup wait: an adaptive playlist may start below HD.
    private static final long LOW_QUALITY_GRACE_MS = 12000L;
    private static final long HD_STARTUP_LIMIT_MS = 25000L;
    private long firstLowAt;
    private boolean hdWaitReported;

    // Avoid temporal aliasing: fixed 2-second steps can repeatedly sample
    // the same phase of a moving clock or other periodic test pattern.
    private static final int[] SAMPLE_DELAYS_MS = {
        1200, 1750, 1450, 2100, 1350, 1900, 1150, 1600
    };
    private int sampleIndex;
    private static final int SAMPLE_WIDTH = 48;
    private static final int SAMPLE_HEIGHT = 32;
    private static final int PIXEL_COUNT = SAMPLE_WIDTH * SAMPLE_HEIGHT;
    // 8 x 8 pixel tiles; combine spatially distributed strong changes
    // so the regional fallback requires more than one active tile.
    private static final int TILE_SIZE = 8;
    private static final int TILE_COLS = SAMPLE_WIDTH / TILE_SIZE;
    private static final int TILE_ROWS = SAMPLE_HEIGHT / TILE_SIZE;
    private static final int TILE_COUNT = TILE_COLS * TILE_ROWS;
    private static final int MIN_STRONG_CHANGED = 24;
    private static final int MIN_STRONG_PER_TILE = 8;
    private static final int MIN_ACTIVE_TILES = 2;

    private static final class MotionEvidence {
        int changed, strongChanged, regions;
        boolean global() { return changed >= PIXEL_COUNT / 25; }
        boolean regional() {
            return strongChanged >= MIN_STRONG_CHANGED && regions >= MIN_ACTIVE_TILES;
        }
        boolean moving() { return global() || regional(); }
    }

    private static MotionEvidence measureMotion(int[] current, int[] before) {
        MotionEvidence evidence = new MotionEvidence();
        if (before == null) return evidence;
        int[] tiles = new int[TILE_COUNT];
        for (int i = 0; i < PIXEL_COUNT; i++) {
            int c = current[i], old = before[i];
            int delta = Math.abs(((c >> 16) & 255) - ((old >> 16) & 255))
                    + Math.abs(((c >> 8) & 255) - ((old >> 8) & 255))
                    + Math.abs((c & 255) - (old & 255));
            if (delta > 30) evidence.changed++;
            if (delta > 60) {
                evidence.strongChanged++;
                int x = i % SAMPLE_WIDTH, y = i / SAMPLE_WIDTH;
                tiles[(y / TILE_SIZE) * TILE_COLS + x / TILE_SIZE]++;
            }
        }
        for (int hits : tiles) if (hits >= MIN_STRONG_PER_TILE) evidence.regions++;
        return evidence;
    }
    private String errorDetail = "";
    // Operation labels contain no stream addresses or credentials.
    private String operation = "başlangıç";
    private String systemDetail(Exception e) {
        return "SYSTEM: " + e.getClass().getSimpleName() + " | İşlem: " + operation;
    }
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
                if (active && msg.arg1 == token) changePreview(msg.getData());
                return true;

            default:
                return false;
        }
    }

    private void changePreview(Bundle data) {
        Surface old = preview;
        Exception previewFailure = null;
        surfaceVersion++;
        if (active && windowStarted) {
            // A detached or replaced preview cannot prove continuous rendering.
            try {
                data.setClassLoader(Surface.class.getClassLoader());
                Surface incoming = data.getParcelable("surface");
                if (incoming != null && incoming != old) incoming.release();
            } catch (Exception ignored) {}
            reportPhase("Önizleme yüzeyi değişti");
            finishWithDetail(generation, "unverified", 0, 0, "Doğrulama: önizleme yüzeyi değişti");
            return;
        }

        try {
            data.setClassLoader(
                Surface.class.getClassLoader());

            preview = data.getParcelable("surface");

            if (player != null) {
                operation = "önizleme yüzeyini bağlama";
                arm(10000);

                player.setSurface(
                    preview != null && preview.isValid()
                        ? preview : null);
            }

        } catch (Exception e) {
            android.util.Log.w("DilekciPlayer", "Preview: " + e.getClass().getSimpleName());
            previewFailure = e;
        } finally {
            if (old != null && old != preview) {
                try { old.release(); }
                catch (RuntimeException e) { if (previewFailure == null) previewFailure = e; }
            }

            if (active) {
                deadline = playDeadline;
            } else {
                disarm();
            }
        }
        if (previewFailure != null && active)
            finishWithDetail(generation, "error", 0, 0, systemDetail(previewFailure));
    }

    private void play(Bundle data) {

        final int g = ++generation;

        active = true;
        errorDetail = "";
        frameRendered = buffering = windowStarted = false;
        stableSince = lastVisualChange = 0L;
        visualGap.reset(0L);
        visualGapReported = false;
        gapRecoveries = 0;
        lastMetricAt = 0L;
        previousFrames = previousDropped = -1;
        frameMetricDetail = "kare sayacı henüz okunmadı";
        startupStartedAt = SystemClock.elapsedRealtime();
        startupRetries = 0;
        firstLowAt = 0L;
        hdWaitReported = false;
        sampleIndex = 0;
        startPosition = lastPosition = frameCount = 0;
        lastPixels = motionAnchorPixels = null;
        motionEvents = regionalMotionEvents = peakChangedPixels = peakActiveRegions = 0;
        surfaceVersion++;
        arm(105000);
        playDeadline = deadline;

        try {
            data.setClassLoader(
                Surface.class.getClassLoader());

            operation = "önizleme yüzeyini okuma";
            preview = data.getParcelable("surface");
            if (preview == null || !preview.isValid()) {
                finishWithDetail(g, "unverified", 0, 0, "Doğrulama: önizleme yüzeyi geçersiz");
                return;
            }

            operation = "oynatıcı oluşturma";
            player = new MediaPlayer();

            operation = "veri kaynağı hazırlama";
            player.setDataSource(
                this,
                Uri.parse(data.getString("url")));

            operation = "oynatıcı ayarları";
            player.setVolume(0, 0);

            player.setWakeMode(
                this,
                PowerManager.PARTIAL_WAKE_LOCK);

            if (preview != null && preview.isValid()) {
                operation = "ilk önizleme yüzeyini bağlama";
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

            player.setOnCompletionListener(p -> { if (active && g == generation && p == player) finish(g, "error", 0, 0); });

            player.setOnPreparedListener(p -> {
                if (!active || g != generation || p != player) return;

                try {
                    reportPhase("İlk görüntü bekleniyor");
                    operation = "oynatmayı başlatma";
                    p.start();
                    sample(g);

                } catch (Exception e) {
                    errorDetail = (e instanceof IllegalStateException ? systemDetail(e) : e.getClass().getSimpleName() + " | İşlem: " + operation);
                    finish(g, "error", 0, 0);
                }
            });

            operation = "asenkron hazırlık";
            player.prepareAsync();

            handler.postAtTime(() -> {
                if (!active || g != generation) return;
                if (visualGap.isWatching()) {
                    finishWithDetail(g, "unverified", 0, 0,
                        "Doğrulama beklemede: sabit görüntü ayrımı sonuçlanmadı | " + frameMetricDetail);
                } else {
                    finishWithDetail(g, frameRendered ? "unverified" : "timeout", 0, 0,
                        frameRendered ? "Doğrulama: 95 sn içinde tamamlanmadı"
                            + (gapRecoveries > 0 ? " | Görüntü geri geldi; yeni 60 sn test tamamlanamadı" : "")
                            : "Zaman aşımı: ilk görüntü oluşmadı");
                }
            }, timerTag,
                SystemClock.uptimeMillis() + 95000);

        } catch (Exception e) {
            errorDetail = (e instanceof IllegalStateException ? systemDetail(e) : e.getClass().getSimpleName() + " | İşlem: " + operation);
            finish(g, "error", 0, 0);
        }
    }

    private void sample(int g) {
        int delay = SAMPLE_DELAYS_MS[sampleIndex];
        if (windowStarted && SystemClock.elapsedRealtime() - lastVisualChange >= 2500L) {
            // Denser sampling during ambiguous pictures; total deadline stays fixed.
            delay = 500 + (sampleIndex % 4) * 200;
        }
        sampleIndex = (sampleIndex + 1) % SAMPLE_DELAYS_MS.length;
        handler.postAtTime(() -> {
            if (!active || g != generation || player == null) return;
            try {
                operation = "oynatma konumu ve durumunu okuma";
                int pos = player.getCurrentPosition();
                int width = player.getVideoWidth(), height = player.getVideoHeight();
                if (!frameRendered || buffering || !player.isPlaying()) {
                    if (windowStarted) finish(g, "stalled", width, height);
                    else sample(g);
                    return;
                }
                if (height > 0 && height < 720) {
                    long now = SystemClock.elapsedRealtime();
                    if (!windowStarted) {
                        if (firstLowAt == 0L) firstLowAt = now;
                        // Do not change the URL, authorization, or quality threshold.
                        // Let MediaPlayer's existing adaptation settle within the original deadline.
                        if (now - firstLowAt < LOW_QUALITY_GRACE_MS
                                && now - startupStartedAt < HD_STARTUP_LIMIT_MS) {
                            if (!hdWaitReported) {
                                hdWaitReported = true;
                                reportPhase("HD kalite bekleniyor (başlangıç " + width + "x" + height + ")");
                            }
                            sample(g);
                            return;
                        }
                    }
                    finishWithDetail(g, "low", width, height,
                        windowStarted
                            ? "Kalite: 60 sn sıkı test sırasında 720p altına düştü"
                            : "Kalite: başlangıç beklemesinden sonra 720p altı (" + width + "x" + height + ")");
                    return;
                }
                if (height < 720 || width <= 0) {
                    if (windowStarted) finishWithDetail(g, "unverified", width, height, "Doğrulama: görüntü boyutu geçersiz (" + width + "x" + height + ")");
                    else sample(g);
                    return;
                }
                if (Build.VERSION.SDK_INT < 24 || preview == null || !preview.isValid()) {
                    finishWithDetail(g, "unverified", width, height,
                        Build.VERSION.SDK_INT < 24 ? "Doğrulama: PixelCopy desteklenmiyor" :
                        preview == null ? "Doğrulama: önizleme yüzeyi yok" : "Doğrulama: önizleme yüzeyi geçersiz");
                    return;
                }
                if (windowStarted && pos <= lastPosition) {
                    finish(g, "stalled", width, height);
                    return;
                }
                final Bitmap frame = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888);
                final int version = surfaceVersion;
                try {
                    PixelCopy.request(preview, frame, result -> {
                        try {
                            if (!active || g != generation) return;
                            if (version != surfaceVersion) { sample(g); return; }
                            if (result != PixelCopy.SUCCESS) {
                                if ((result == PixelCopy.ERROR_SOURCE_NO_DATA || result == PixelCopy.ERROR_TIMEOUT)
                                        && retryStartup(g, "PixelCopy " + result)) return;
                                // Capture failure is not proof that the channel failed.
                                finishWithDetail(g, "error", width, height, "SYSTEM: PixelCopy hata kodu " + result);
                                return;
                            }
                            int[] pixels = new int[PIXEL_COUNT];
                            frame.getPixels(pixels, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT);
                            int bright = 0;
                            for (int c : pixels) {
                                int r = (c >> 16) & 255, gr = (c >> 8) & 255, bl = c & 255;
                                if (Math.max(r, Math.max(gr, bl)) > 24) bright++;
                            }
                            if (bright < PIXEL_COUNT / 20) {
                                if (retryStartup(g, "ilk görüntü karanlık")) return;
                                finishWithDetail(g, "unverified", width, height, "Doğrulama: karanlık görüntü (" + bright + "/" + PIXEL_COUNT + " piksel)");
                                return;
                            }
                            long now = SystemClock.elapsedRealtime();
                            boolean moving = false;
                            if (!windowStarted) {
                                reportPhase("60 sn kesintisiz görüntü testi (" + width + "x" + height + ")");
                                windowStarted = true;
                                stableSince = lastVisualChange = now;
                                visualGap.reset(now);
                                sampleFrameMetrics(now);
                                startPosition = pos;
                                motionAnchorPixels = pixels;
                            } else {
                                // Compare both consecutive images and the last meaningful image.
                                // Slow movement can build up without hiding a truly frozen frame.
                                MotionEvidence recent = measureMotion(pixels, lastPixels);
                                MotionEvidence anchor = measureMotion(pixels, motionAnchorPixels);
                                peakChangedPixels = Math.max(peakChangedPixels,
                                    Math.max(recent.changed, anchor.changed));
                                peakActiveRegions = Math.max(peakActiveRegions,
                                    Math.max(recent.regions, anchor.regions));
                                moving = recent.moving() || anchor.moving();
                                if (moving) {
                                    motionEvents++;
                                    if (!recent.global() && !anchor.global()) regionalMotionEvents++;
                                    lastVisualChange = now;
                                    motionAnchorPixels = pixels;
                                }
                            }
                            int visualState = visualGap.observe(now, moving);
                            if (visualState == VisualGapGuard.WATCHING) {
                                sampleFrameMetrics(now);
                                if (!visualGapReported) {
                                    visualGapReported = true;
                                    reportPhase("Sabit görüntü gözleniyor; kesin donma değil | " + frameMetricDetail);
                                }
                            } else if (visualState == VisualGapGuard.RECOVERED) {
                                // A new uninterrupted 60 s window must be earned.
                                // Do not count seconds before the ambiguous gap.
                                gapRecoveries++;
                                visualGapReported = false;
                                stableSince = now;
                                startPosition = pos;
                                frameCount = 0;
                                reportPhase("Görüntü yeniden değişti; 60 sn sıkı test yeniden başladı");
                            }
                            frameCount++;
                            lastPixels = pixels;
                            lastPosition = pos;
                            long elapsed = now - stableSince;
                            if (elapsed >= STABLE_MS && frameCount >= 25) {
                                if (visualGap.isWatching()) {
                                    // Neither pixels nor the optional frame counter establishes
                                    // presentation freshness. Keep the current row pending.
                                    finishWithDetail(g, "unverified", width, height,
                                        "Doğrulama beklemede: sabit görüntü ayrımı sonuçlanmadı | " + frameMetricDetail
                                        + " | Hareket örneği: " + motionEvents);
                                } else if ((long)pos - startPosition < elapsed * 8 / 10) {
                                    finish(g, "stalled", width, height);
                                } else {
                                    finish(g, "strict_ok", width, height);
                                }
                                return;
                            }
                            sample(g);
                        } catch (RuntimeException ex) {
                            if (active && g == generation) finishWithDetail(g, "error", width, height, "SYSTEM: görüntü örnekleme hatası " + ex.getClass().getSimpleName());
                        } finally {
                            frame.recycle();
                        }
                    }, handler);
                } catch (RuntimeException ex) {
                    frame.recycle();
                    finishWithDetail(g, "error", width, height, "SYSTEM: PixelCopy istek hatası " + ex.getClass().getSimpleName());
                }
            } catch (Exception e) {
                errorDetail = (e instanceof IllegalStateException ? systemDetail(e) : e.getClass().getSimpleName() + " | İşlem: " + operation);
                finish(g, "error", 0, 0);
            }
        }, timerTag, SystemClock.uptimeMillis() + delay);
    }

    // Only retry temporary initial capture failures, never during the strict window.
    private boolean retryStartup(int g, String reason) {
        if (!active || g != generation || windowStarted
                || startupRetries >= MAX_STARTUP_RETRIES
                || SystemClock.elapsedRealtime() - startupStartedAt + 2500L > STARTUP_RETRY_LIMIT_MS) {
            return false;
        }
        startupRetries++;
        reportPhase("Başlangıç görüntüsü yeniden bekleniyor (" + startupRetries
                + "/" + MAX_STARTUP_RETRIES + "): " + reason);
        sample(g);
        return true;
    }

    // Record a diagnostic reason without changing the existing classification.
    private void finishWithDetail(int g, String result, int width, int height, String detail) {
        if (!active || g != generation) return;
        errorDetail = detail;
        finish(g, result, width, height);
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
        lastPixels = motionAnchorPixels = null;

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


package com.dilekci.scanner.ai.pro;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.*;
import android.net.Uri;
import android.view.Surface;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class ScanService extends Service {

    public static final String STOP =
        "com.dilekci.scanner.ai.pro.STOP";
    public static final String START =
        "com.dilekci.scanner.ai.pro.START";

    public static volatile String status = "Tarama bekleniyor";
    public static volatile boolean running = false;
    public static volatile Surface surface;

    private static volatile ScanService instance;
    private HandlerThread worker;
    private Handler handler;
    private volatile boolean destroyed;
    private volatile boolean stopRequested;

    private Messenger remote;
    private Messenger replies;
    private ServiceConnection connection;
    private boolean inFlight;

    private int recoveries, connectionFailures, consecutiveErrors;
    private String lastDetail = "", lastSaveError = "";
    private boolean checkingRecovery;
    private int retryCount, dirtyCount;
    private long lastSavedAt;
    private boolean dirty;

    private final Runnable deadline =
        () -> recover("Oynatıcı zaman aşımı");

    private SQLiteDatabase queueDb;

    private void openQueue() {
        queueDb = openOrCreateDatabase(
            "scan_queue_v10_test.sqlite",
            MODE_PRIVATE, null);

        queueDb.execSQL(
            "CREATE TABLE IF NOT EXISTS pending (" +
            "id INTEGER PRIMARY KEY," +
            "url TEXT UNIQUE NOT NULL," +
            "name TEXT NOT NULL)");
    }

    private void closeQueue() {
        if (queueDb != null) {
            queueDb.close();
            queueDb = null;
        }
    }

    private void addQueue(String url, String name) {
        ContentValues v = new ContentValues();
        v.put("url", url);
        v.put("name", name);

        queueDb.insertWithOnConflict(
            "pending", null, v,
            SQLiteDatabase.CONFLICT_IGNORE);
    }

    private final LinkedHashMap<String,String> passed =
        new LinkedHashMap<>();

    private final Map<String,String> bestUrl =
        new HashMap<>();

    private final Map<String,Long> bestQuality =
        new HashMap<>();

    private int duplicates;
    private int total;
    private String currentUrl, currentName;
    private int index, token, failed, lowQuality;
    private int stalled, timedOut, saveErrors;

    private Uri exportUri;
    private String exportName;

    private String channelKey(String name, String url) {
        String key = name.toLowerCase(Locale.ROOT)
            .trim().replaceAll("\\s+", " ");

        key = key.replaceAll(
            "(?:[ _-]+(?:uhd|fhd|hd|sd|4k|2160p|1080p|720p|480p))+$",
            "").trim();

        return key.isEmpty() || key.equals("kanal")
            ? "url:" + url : "name:" + key;
    }

    private String counters() {
        return " | Başarılı: " + passed.size()
            + " | Hata: " + failed
            + " | Tekrarlanan: " + duplicates
            + " | Düşük kalite: " + lowQuality
            + " | Takılan: " + stalled
            + " | Zaman aşımı: " + timedOut
            + " | Kayıt hatası: " + saveErrors
            + " | Kurtarma: " + recoveries
            + (lastDetail.isEmpty() ? "" :
                " | Oynatıcı: " + lastDetail)
            + (lastSaveError.isEmpty() ? "" :
                " | Kayıt: " + lastSaveError);
    }

    private void connect() {
        if (!running || destroyed ||
            stopRequested || connection != null) return;

        ServiceConnection c = new ServiceConnection() {
            public void onServiceConnected(
                ComponentName n, IBinder binder) {

                handler.post(() -> {
                    if (connection != this || !running) return;

                    handler.removeCallbacks(deadline);
                    remote = new Messenger(binder);
                    connectionFailures = 0;

                    if (currentUrl != null) playCurrent();
                    else next();
                });
            }

            public void onServiceDisconnected(ComponentName n) {
                handler.post(() -> {
                    if (connection == this)
                        recover("Oynatıcı yeniden başlatılıyor");
                });
            }

            public void onBindingDied(ComponentName n) {
                onServiceDisconnected(n);
            }

            public void onNullBinding(ComponentName n) {
                onServiceDisconnected(n);
            }
        };

        connection = c;

        try {
            if (!bindService(
                new Intent(this, PlayerService.class),
                c, Context.BIND_AUTO_CREATE)) {

                connection = null;
                recover("Bağlantı kurulamadı");
                return;
            }
        } catch (Exception e) {
            connection = null;
            recover("Bağlantı kurulamadı");
            return;
        }

        handler.postDelayed(deadline, 15000);
    }

    private void disconnect() {
        handler.removeCallbacks(deadline);

        ServiceConnection c = connection;
        connection = null;
        remote = null;

        if (c != null) {
            try {
                unbindService(c);
            } catch (Exception ignored) {}
        }
    }

    private void recover(String reason) {
        if (!running || destroyed || stopRequested) return;

        boolean had = inFlight;
        inFlight = false;
        token++;
        disconnect();

        if (had) {
            recoveries++;

            if (retryCount++ >= 1) {
                failed++;
                timedOut++;
                index++;
                currentUrl = null;
                currentName = null;
                retryCount = 0;
            }

            checkingRecovery = true;
            consecutiveErrors = 0;

        } else if (++connectionFailures >= 3) {
            end("Oynatıcı bağlantısı kurulamadı." + counters());
            return;
        }

        update(reason + " | " + index + "/" + total + counters());
        handler.postDelayed(this::connect, 1500);
    }

    private boolean receive(Message msg) {
        if (msg.what != PlayerService.RESULT) return false;

        if (!running || !inFlight ||
            stopRequested || msg.arg1 != token) return true;

        Bundle data = msg.getData();

        String result = data.getString("result", "error");
        lastDetail = data.getString("detail", "");

        if ("error".equals(result)) consecutiveErrors++;
        else consecutiveErrors = 0;

        if ("ok".equals(result)) checkingRecovery = false;

        finish(result, data.getInt("width"), data.getInt("height"));
        return true;
    }

    public static void setPreview(Surface s) {
        surface = s;
        ScanService service = instance;

        if (service != null && service.handler != null)
            service.handler.post(service::sendPreview);
    }

    private void sendPreview() {
        if (remote == null || !inFlight || !running) return;

        Message m = Message.obtain(null, PlayerService.PREVIEW);
        Bundle b = new Bundle();

        Surface p = surface;
        b.putParcelable("surface",
            p != null && p.isValid() ? p : null);

        m.setData(b);

        try {
            remote.send(m);
        } catch (Exception e) {
            recover("Önizleme bağlantısı kesildi");
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();

        worker = new HandlerThread(
            "DilekciScan",
            android.os.Process.THREAD_PRIORITY_BACKGROUND);

        worker.start();
        handler = new Handler(worker.getLooper());

        replies = new Messenger(
            new Handler(worker.getLooper(), this::receive));

        instance = this;

        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class)
                .createNotificationChannel(
                    new NotificationChannel(
                        "scan",
                        "Kanal tarama",
                        NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification notification() {
        Intent stop = new Intent(this, ScanService.class)
            .setAction(STOP);

        PendingIntent action = PendingIntent.getService(
            this, 1, stop,
            PendingIntent.FLAG_IMMUTABLE |
            PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b =
            Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, "scan")
            : new Notification.Builder(this);

        return b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Dilekçi IPTV tarama")
            .setContentText(status)
            .setOngoing(running)
            .addAction(android.R.drawable.ic_media_pause,
                "Durdur", action)
            .build();
    }

    private void update(String s) {
        status = s;
        getSystemService(NotificationManager.class)
            .notify(71, notification());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {

        if (intent == null || STOP.equals(intent.getAction())) {
            stopRequested = true;
            handler.post(() -> end(
                "Tarama durduruldu." + counters()));
            return START_NOT_STICKY;
        }

        if (!START.equals(intent.getAction()) || running)
            return START_NOT_STICKY;

        stopRequested = false;
        running = true;
        status = "SQLite liste hazırlanıyor";

        startForeground(71, notification());
        handler.post(this::begin);

        return START_NOT_STICKY;
    }

    private void begin() {
        if (destroyed || !running || stopRequested) return;

        token++;
        disconnect();
        inFlight = false;

        recoveries = connectionFailures = consecutiveErrors = 0;
        checkingRecovery = false;
        lastDetail = lastSaveError = "";

        closeQueue();
        passed.clear();
        bestUrl.clear();
        bestQuality.clear();

        retryCount = dirtyCount = 0;
        dirty = false;
        lastSavedAt = SystemClock.elapsedRealtime();

        index = total = duplicates = 0;
        failed = lowQuality = stalled = timedOut = saveErrors = 0;

        currentUrl = currentName = null;
        exportUri = null;

        exportName = "DILEKCI_BASARILI_"
            + System.currentTimeMillis() + ".m3u";

        try {
            openQueue();
            queueDb.beginTransaction();

            try {
                queueDb.delete("pending", null, null);

                try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(
                        openFileInput("scan_queue.m3u"),
                        StandardCharsets.UTF_8))) {

                    String line;
                    String name = "Kanal";

                    while ((line = r.readLine()) != null) {

                        if (stopRequested || destroyed) break;

                        line = line.replace("\uFEFF", "").trim();

                        if (line.startsWith("#EXTINF:")) {
                            int c = line.indexOf(',');
                            name = c >= 0
                                ? line.substring(c + 1)
                                : "Kanal";

                        } else if (line.startsWith("https://")
                            || line.startsWith("http://")) {

                            addQueue(line, name.trim().isEmpty()
                                ? "Kanal" : name.trim());

                            name = "Kanal";
                        }
                    }
                }

                if (!stopRequested && !destroyed)
                    queueDb.setTransactionSuccessful();

            } finally {
                queueDb.endTransaction();
            }

            if (stopRequested || destroyed) return;

            try (Cursor c = queueDb.rawQuery(
                "SELECT COUNT(*) FROM pending", null)) {

                if (c.moveToFirst()) total = c.getInt(0);
            }

        } catch (Exception e) {
            end("SQLite liste hatası: "
                + e.getClass().getSimpleName());
            return;
        }

        if (total == 0) {
            end("Liste boş");
            return;
        }

        connect();
    }

    private void next() {
        if (!running || destroyed ||
            stopRequested || inFlight) return;

        if (index >= total) {
            end("Bitti: " + index + "/" + total + counters());
            return;
        }

        if (remote == null) {
            connect();
            return;
        }

        try {
            long rowId = -1;

            try (Cursor c = queueDb.rawQuery(
                "SELECT id,url,name FROM pending ORDER BY id LIMIT 1",
                null)) {

                if (c.moveToFirst()) {
                    rowId = c.getLong(0);
                    currentUrl = c.getString(1);
                    currentName = c.getString(2);
                }
            }

            if (rowId == -1) {
                end("Liste tamamlandı." + counters());
                return;
            }

            queueDb.delete("pending", "id=?",
                new String[]{Long.toString(rowId)});

        } catch (Exception e) {
            end("SQLite kuyruk hatası: "
                + e.getClass().getSimpleName());
            return;
        }

        retryCount = 0;
        playCurrent();
    }

    private void playCurrent() {
        if (!running || destroyed || stopRequested ||
            remote == null || currentUrl == null) return;

        inFlight = true;
        int t = ++token;

        update("Test: " + currentName
            + " | " + (index + 1) + "/" + total
            + counters());

        Message m = Message.obtain(null, PlayerService.PLAY);
        m.arg1 = t;
        m.replyTo = replies;

        Bundle b = new Bundle();
        b.putString("url", currentUrl);

        Surface p = surface;
        b.putParcelable("surface",
            p != null && p.isValid() ? p : null);

        m.setData(b);

        handler.removeCallbacks(deadline);
        handler.postDelayed(deadline, 85000);

        try {
            remote.send(m);
        } catch (Exception e) {
            recover("Oynatıcı bağlantısı kesildi");
        }
    }

    private void finish(String result, int width, int height) {
        handler.removeCallbacks(deadline);
        inFlight = false;
        token++;

        if (("error".equals(result) ||
             "timeout".equals(result) ||
             "stalled".equals(result)) && retryCount++ == 0) {

            handler.postDelayed(this::playCurrent, 1000);
            return;
        }

        if ("ok".equals(result) && height >= 720) {

            String u = currentUrl;
            String name = currentName;
            String key = channelKey(name, u);

            long quality = (long) height * 100000L + width;
            String previous = bestUrl.get(key);

            if (previous != null) {
                duplicates++;
                failed++;
            }

            if (previous == null ||
                quality > bestQuality.get(key)) {

                if (previous != null) passed.remove(previous);

                passed.put(u, name);
                bestUrl.put(key, u);
                bestQuality.put(key, quality);

                dirty = true;
                dirtyCount++;

                if (dirtyCount >= 25 ||
                    SystemClock.elapsedRealtime()
                    - lastSavedAt >= 60000) {

                    flushResults();
                }
            }

        } else {
            failed++;

            if ("low".equals(result)) lowQuality++;
            if ("stalled".equals(result)) stalled++;
            if ("timeout".equals(result)) timedOut++;
        }

        currentUrl = null;
        currentName = null;
        index++;

        if (consecutiveErrors >= 3) {
            consecutiveErrors = 0;
            recoveries++;
            disconnect();
            handler.postDelayed(this::connect, 1500);
            return;
        }

        handler.postDelayed(this::next, 250);
    }

    private void flushResults() {
        if (!dirty) return;

        try {
            save();
            dirty = false;
            dirtyCount = 0;
            lastSavedAt = SystemClock.elapsedRealtime();
            lastSaveError = "";

        } catch (Exception e) {
            saveErrors++;
            lastSaveError = e.getClass().getSimpleName();
        }
    }

    private void save() throws IOException {

        if (Build.VERSION.SDK_INT >= 29) {

            if (exportUri == null) {
                ContentValues v = new ContentValues();

                v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    exportName);

                v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                    "audio/x-mpegurl");

                v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);

                exportUri = getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    v);
            }

            if (exportUri == null) throw new IOException();

            try (OutputStream o = getContentResolver()
                .openOutputStream(exportUri, "wt")) {

                if (o == null) throw new IOException();
                writePassed(o);
            }

        } else {
            try (FileOutputStream o =
                openFileOutput(exportName, MODE_PRIVATE)) {

                writePassed(o);
            }
        }
    }

    private void writePassed(OutputStream stream)
        throws IOException {

        BufferedWriter writer = new BufferedWriter(
            new OutputStreamWriter(
                stream, StandardCharsets.UTF_8));

        writer.write("#EXTM3U\n");

        for (Map.Entry<String,String> e : passed.entrySet()) {

            writer.write("#EXTINF:-1,");
            writer.write(e.getValue()
                .replace('\n', ' ').replace('\r', ' '));

            writer.write('\n');
            writer.write(e.getKey());
            writer.write('\n');
        }

        writer.flush();
    }

    private void end(String s) {
        running = false;
        token++;
        inFlight = false;

        handler.removeCallbacksAndMessages(null);

        flushResults();

        if (dirty)
            s += " | Son kayıt başarısız: " + lastSaveError;

        if (remote != null) {
            try {
                remote.send(Message.obtain(
                    null, PlayerService.STOP));
            } catch (Exception ignored) {}
        }

        disconnect();
        closeQueue();

        passed.clear();
        bestUrl.clear();
        bestQuality.clear();

        currentUrl = null;
        currentName = null;

        status = s;

        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        stopRequested = true;

        if (instance == this) instance = null;

        handler.post(() -> {
            token++;
            inFlight = false;

            handler.removeCallbacksAndMessages(null);

            flushResults();
            disconnect();
            closeQueue();

            passed.clear();
            bestUrl.clear();
            bestQuality.clear();

            worker.quitSafely();
        });

        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}

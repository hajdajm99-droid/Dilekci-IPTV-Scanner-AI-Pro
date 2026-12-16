package com.dilekci.scanner.ai.pro;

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
    private int token;
    private int generation;
    private boolean active;

    @Override
    public void onCreate() {
        super.onCreate();
        worker = new HandlerThread("DilekciPlayer");
        worker.start();
        handler = new Handler(worker.getLooper(),
            this::receive);
        messenger = new Messenger(handler);
    }

    private boolean receive(Message msg) {
        switch (msg.what) {
            case PLAY:
                release();
                client = msg.replyTo;
                token = msg.arg1;
                play(msg.getData());
                return true;

            case STOP:
                release();
                return true;

            case PREVIEW:
                try {
                    Surface s = msg.getData()
                        .getParcelable("surface");
                    if (player != null) {
                        player.setSurface(
                            s != null && s.isValid()
                                ? s : null);
                    }
                } catch (Exception ignored) {}
                return true;

            default:
                return false;
        }
    }

    private void play(Bundle data) {
        final int g = ++generation;
        active = true;

        try {
            player = new MediaPlayer();
            player.setDataSource(this,
                Uri.parse(data.getString("url")));
            player.setVolume(0, 0);

            Surface s = data.getParcelable("surface");

            if (s != null && s.isValid()) {
                player.setSurface(s);
            }

            player.setOnErrorListener((p, w, e) -> {
                finish(g, "error", 0, 0);
                return true;
            });

            player.setOnCompletionListener(p ->
                finish(g, "error", 0, 0));

            player.setOnPreparedListener(p -> {
                if (!active || g != generation) return;
                try {
                    p.start();
                    sample(g, 0, -1, 0);
                } catch (Exception e) {
                    finish(g, "error", 0, 0);
                }
            });

            player.prepareAsync();

            handler.postDelayed(() ->
                finish(g, "timeout", 0, 0), 60000);

        } catch (Exception e) {
            finish(g, "error", 0, 0);
        }
    }

    private void sample(int g, int count,
                        int last, int misses) {

        handler.postDelayed(() -> {

            if (!active || g != generation
                    || player == null) return;

            try {
                int pos = player.getCurrentPosition();
                boolean moving = player.isPlaying()
                    && (last < 0 || pos > last);

                int bad = moving ? 0 : misses + 1;

                if (bad >= 3) {
                    finish(g, "stalled", 0, 0);
                    return;
                }

                int height = player.getVideoHeight();
                int width = player.getVideoWidth();

                if (count >= 3 && height > 0
                        && height < 720) {
                    finish(g, "low", width, height);
                    return;
                }

                if (count >= 14 && moving
                        && height >= 720) {
                    finish(g, "ok", width, height);
                    return;
                }

                sample(g, moving ? count + 1 : 0,
                    pos, bad);

            } catch (Exception e) {
                finish(g, "error", 0, 0);
            }

        }, 2000);
    }

    private void finish(int g, String result,
                        int width, int height) {

        if (!active || g != generation) return;

        active = false;

        Message reply = Message.obtain(null, RESULT);
        reply.arg1 = token;

        Bundle data = new Bundle();
        data.putString("result", result);
        data.putInt("width", width);
        data.putInt("height", height);
        reply.setData(data);

        release();

        try {
            if (client != null) client.send(reply);
        } catch (RemoteException ignored) {}
    }

    private void release() {
        active = false;
        generation++;

        handler.removeCallbacksAndMessages(null);

        MediaPlayer old = player;
        player = null;

        if (old != null) {
            try {
                old.setOnPreparedListener(null);
                old.setOnErrorListener(null);
                old.setOnCompletionListener(null);
                old.release();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return messenger.getBinder();
    }

    @Override
    public void onDestroy() {
        handler.post(() -> {
            release();
            worker.quitSafely();
        });
        super.onDestroy();
    }
}

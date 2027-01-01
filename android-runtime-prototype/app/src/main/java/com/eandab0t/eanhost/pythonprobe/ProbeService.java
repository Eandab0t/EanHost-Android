package com.eandab0t.eanhost.pythonprobe;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;
import java.io.File;
import java.util.concurrent.TimeUnit;

/** Finite opt-in foreground probe, not an arbitrary workload supervisor. */
public final class ProbeService extends Service {
    public static final String START = "com.eandab0t.eanhost.pythonprobe.START";
    public static final String STOP = "com.eandab0t.eanhost.pythonprobe.STOP";
    private static final String CHANNEL = "python_probe";
    private static final long MAX_RUN_NS = TimeUnit.MINUTES.toNanos(5);
    private static volatile String status = "Stopped. Start to initialize embedded CPython.";
    private volatile boolean stopping;
    private Thread worker;
    public static String status() { return status; }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Python runtime probe", NotificationManager.IMPORTANCE_LOW));
        }
    }
    @SuppressWarnings("deprecation")
    private Notification notification() {
        Intent stop = new Intent(this, ProbeService.class).setAction(STOP);
        PendingIntent stopAction = PendingIntent.getService(this, 1, stop,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("EanHost Python Lab")
            .setContentText("Bounded embedded runtime test (up to 5 minutes)")
            .setOngoing(true).addAction(android.R.drawable.ic_media_pause, "Stop", stopAction).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !START.equals(intent.getAction())) {
            if (intent != null && STOP.equals(intent.getAction())) {
                stopping = true;
                if (worker != null) worker.interrupt();
                else stopSelf();
            } else if (worker == null) stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(1, notification());
        if (worker != null && worker.isAlive()) return START_NOT_STICKY;
        stopping = false;
        status = "Initializing embedded CPython...";
        worker = new Thread(() -> {
            long begin = System.nanoTime();
            try {
                while (!stopping && System.nanoTime() - begin < MAX_RUN_NS) {
                    String observed = EmbeddedPython.tick(this, new File(getFilesDir(), "probe"));
                    status = "Running (real interpreter):\n" + observed;
                    Thread.sleep(5000);
                }
                status = "Stopped. Counter saved in app-private SQLite.";
            } catch (InterruptedException e) {
                status = "Stopped. Counter saved in app-private SQLite.";
            } catch (Exception | LinkageError e) {
                status = "Runtime error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                // Finish on the service thread to avoid a start/finish race.
                new android.os.Handler(getMainLooper()).post(() -> {
                    worker = null;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
            }
        }, "embedded-python-probe");
        worker.start();
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() {
        stopping = true;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}

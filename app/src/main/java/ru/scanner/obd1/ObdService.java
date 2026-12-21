package ru.scanner.obd1;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Служба переднего плана: пока она работает, система не замораживает приложение в фоне,
 * и опрос адаптера (он идёт в MainActivity) продолжается, а виджет получает свежие данные.
 * Сама ничего не опрашивает, только держит процесс и показывает уведомление.
 */
public class ObdService extends Service {
    private static final String CH = "obd_bg";
    private static final int ID = 7;
    private static volatile boolean running = false;
    private static volatile long lastNotify = 0;

    public static boolean isRunning() {
        return running;
    }

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, ObdService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (RuntimeException ignored) {
            // например, запуск из фона запрещён системой: тогда просто без фоновой работы
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, ObdService.class));
        } catch (RuntimeException ignored) {
        }
        running = false;
    }

    /** Обновляет текст уведомления (не чаще раза в 5 секунд). */
    public static void update(Context ctx, String text) {
        if (!running) return;
        long now = System.currentTimeMillis();
        if (now - lastNotify < 5000) return;
        lastNotify = now;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(ID, build(ctx, text));
        } catch (RuntimeException ignored) {
        }
    }

    private static Notification build(Context ctx, String text) {
        Intent open = new Intent(ctx, MainActivity.class);
        // как запуск с рабочего стола: уже открытое приложение просто выходит на передний план
        open.setAction(Intent.ACTION_MAIN);
        open.addCategory(Intent.CATEGORY_LAUNCHER);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent pi = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(ctx, CH);
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Сканер OBD-1")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(new NotificationChannel(CH, "Работа в фоне", NotificationManager.IMPORTANCE_LOW));
            Notification n = build(this, "Читаю данные адаптера");
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(ID, n);
            running = true;
        } catch (RuntimeException e) {
            running = false;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

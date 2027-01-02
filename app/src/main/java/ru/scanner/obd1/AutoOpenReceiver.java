package ru.scanner.obd1;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Открывает приложение, когда телефон подключился к Wi-Fi адаптера. Система сама будит приёмник при появлении
 * Wi-Fi сети (регистрация через PendingIntent переживает закрытие приложения), а он проверяет, отвечает ли на
 * этой сети адаптер (порт 502). Поверх экрана приложение открывается, если выдано разрешение «Поверх других
 * приложений», иначе приходит уведомление, по нажатию на которое приложение откроется.
 */
public class AutoOpenReceiver extends BroadcastReceiver {
    static final String ACTION_NET = "ru.scanner.obd1.NET_AVAILABLE";
    private static final String PREFS = "widget";
    private static final String CH = "obd_found";
    private static final long DEBOUNCE_MS = 90_000;
    private static final long PROBE_GAP_MS = 60_000;
    private static long lastProbeAt;

    static PendingIntent pending(Context c) {
        Intent i = new Intent(c, AutoOpenReceiver.class).setAction(ACTION_NET);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        return PendingIntent.getBroadcast(c, 21, i, fl);
    }

    public static void register(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest rq = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
            cm.registerNetworkCallback(rq, pending(c));
        } catch (RuntimeException ignored) {
        }
    }

    public static void unregister(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.unregisterNetworkCallback(pending(c));
        } catch (RuntimeException ignored) {
        }
    }

    public static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("autoOpen", false);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("autoOpen", on).apply();
        if (on) register(c); else unregister(c);
    }

    @Override
    public void onReceive(final Context ctx, final Intent intent) {
        if (!enabled(ctx)) return;
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)) {
            register(ctx);
            return;
        }
        if (!ACTION_NET.equals(a) || MainActivity.foreground) return;
        // приложение уже держит связь с адаптером (фон/служба): лишние соединения адаптеру вредны
        if (System.currentTimeMillis() - MainActivity.lastOkAt < 15_000) return;
        // событий сети много (например, когда запускается музыка): проверяем не чаще раза в минуту
        synchronized (AutoOpenReceiver.class) {
            long t = System.currentTimeMillis();
            if (t - lastProbeAt < PROBE_GAP_MS) return;
            lastProbeAt = t;
        }
        final SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - p.getLong("autoOpenAt", 0) < DEBOUNCE_MS) return;
        final PendingResult pr = goAsync();
        final Network given = intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (adapterOn(ctx, given)) {
                        p.edit().putLong("autoOpenAt", System.currentTimeMillis()).apply();
                        launch(ctx);
                    }
                } catch (RuntimeException ignored) {
                } finally {
                    pr.finish();
                }
            }
        }).start();
    }

    /** Есть ли на подключённой Wi-Fi сети адаптер (открытый порт 502 по известному или шлюзовому адресу). */
    private static boolean adapterOn(Context ctx, Network given) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        List<Network> nets = new ArrayList<Network>();
        if (given != null) nets.add(given);
        else for (Network n : cm.getAllNetworks()) nets.add(n);
        String last = ctx.getSharedPreferences("link", Context.MODE_PRIVATE).getString("lastGood", "");
        for (Network n : nets) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            List<String> ips = new ArrayList<String>();
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) for (RouteInfo r : lp.getRoutes()) {
                if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address) ips.add(r.getGateway().getHostAddress());
            }
            if (!ips.contains("192.168.4.1")) ips.add("192.168.4.1");
            if (last != null && !last.isEmpty() && !ips.contains(last)) ips.add(last);
            for (String ip : ips) {
                Socket s = new Socket();
                try {
                    n.bindSocket(s);
                    s.connect(new InetSocketAddress(ip, 502), 1500);
                    try { s.setSoLinger(true, 0); } catch (Exception ignored) { }
                    return true;
                } catch (Exception ignored) {
                } finally {
                    try { s.close(); } catch (Exception ignored) { }
                }
            }
        }
        return false;
    }

    private static Intent openIntent(Context c) {
        Intent open = new Intent(c, MainActivity.class);
        open.setAction(Intent.ACTION_MAIN);
        open.addCategory(Intent.CATEGORY_LAUNCHER);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return open;
    }

    private static void launch(Context ctx) {
        if (FloatingGauge.canDraw(ctx)) {
            try {
                ctx.startActivity(openIntent(ctx));
                return;
            } catch (RuntimeException ignored) {
            }
        }
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, "Адаптер найден", NotificationManager.IMPORTANCE_HIGH));
            PendingIntent pi = PendingIntent.getActivity(ctx, 22, openIntent(ctx), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(ctx, CH).setSmallIcon(R.drawable.ic_stat).setContentTitle("Сканер OBD-1")
                    .setContentText("Подключились к адаптеру. Нажмите, чтобы открыть приборы").setContentIntent(pi).setAutoCancel(true).build();
            nm.notify(31, n);
        } catch (RuntimeException ignored) {
        }
    }
}

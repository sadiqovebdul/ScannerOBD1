package ru.scanner.obd1;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Автообновление из GitHub Releases (тег latest).
 * Номер сборки читается из описания релиза: строка «versionCode: N». Если N больше установленного,
 * предлагается обновление. Загрузка идёт через сеть с интернетом (не через Wi-Fi адаптера, у него
 * интернета нет), установка через системный PackageInstaller (нужно разрешение «Установка из
 * неизвестных источников» для этого приложения).
 */
public class Updater {
    public static final String ACTION = "ru.scanner.obd1.INSTALL_RESULT";
    private static final String API = "https://api.github.com/repos/sadiqovebdul/ScannerOBD1/releases/tags/latest";

    public interface Listener {
        void onState(JSONObject o);
    }

    private final Context ctx;
    private final Listener listener;
    private volatile String apkUrl;
    private volatile long apkSize;
    private volatile int latestCode;
    private volatile boolean busy;
    private BroadcastReceiver receiver;

    public Updater(Context ctx, Listener listener) {
        this.ctx = ctx;
        this.listener = listener;
    }

    // ------------------------------------------------------------------ версия

    @SuppressWarnings("deprecation")
    public int currentCode() {
        try {
            PackageInfo i = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return i.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    public String currentName() {
        try {
            PackageInfo i = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return i.versionName == null ? "" : i.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ приём результата установки

    public void register() {
        receiver = new BroadcastReceiver() {
            @Override
            @SuppressWarnings("deprecation")
            public void onReceive(Context c, Intent i) {
                int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(confirm);
                    }
                } else if (st != PackageInstaller.STATUS_SUCCESS) {
                    String m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    emit(false, "error", "msg", "Установка не удалась" + (m == null ? "" : ": " + m));
                }
            }
        };
        IntentFilter f = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else ctx.registerReceiver(receiver, f);
    }

    public void unregister() {
        try {
            if (receiver != null) ctx.unregisterReceiver(receiver);
        } catch (RuntimeException ignored) {
        }
        receiver = null;
    }

    // ------------------------------------------------------------------ проверка

    public void check(final boolean silent) {
        if (busy) return;
        busy = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doCheck(silent);
                } finally {
                    busy = false;
                }
            }
        }, "updater-check");
        t.setDaemon(true);
        t.start();
    }

    private void doCheck(boolean silent) {
        emit(silent, "checking");
        Network net = internetNetwork();
        if (net == null) {
            emit(silent, "error", "msg", "Нет интернета. Отключись от Wi-Fi адаптера или включи мобильные данные.");
            return;
        }
        try {
            String body = new String(httpGet(net, API, true), "UTF-8");
            JSONObject j = new JSONObject(body);
            Matcher m = Pattern.compile("versionCode:\\s*(\\d+)").matcher(j.optString("body", ""));
            int latest = m.find() ? Integer.parseInt(m.group(1)) : 0;
            String url = null;
            long size = 0;
            JSONArray assets = j.optJSONArray("assets");
            if (assets != null) {
                for (int k = 0; k < assets.length(); k++) {
                    JSONObject a = assets.getJSONObject(k);
                    if (a.optString("name", "").endsWith(".apk")) {
                        url = a.optString("browser_download_url", null);
                        size = a.optLong("size", 0);
                        break;
                    }
                }
            }
            if (url == null) {
                emit(silent, "error", "msg", "В релизе нет файла APK.");
                return;
            }
            int cur = currentCode();
            apkUrl = url;
            apkSize = size;
            latestCode = latest;
            if (latest > cur) {
                emit(silent, "available", "cur", cur, "latest", latest, "size", size);
            } else {
                emit(silent, "none", "cur", cur, "latest", latest);
            }
        } catch (Exception e) {
            emit(silent, "error", "msg", e.getMessage() == null ? "Не удалось проверить обновление." : e.getMessage());
        }
    }

    // ------------------------------------------------------------------ установка

    public void install() {
        if (busy) return;
        busy = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doInstall();
                } finally {
                    busy = false;
                }
            }
        }, "updater-install");
        t.setDaemon(true);
        t.start();
    }

    private void doInstall() {
        if (apkUrl == null) {
            emit(false, "error", "msg", "Сначала проверь обновления.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (RuntimeException ignored) {
            }
            emit(false, "perm");
            return;
        }
        Network net = internetNetwork();
        if (net == null) {
            emit(false, "error", "msg", "Нет интернета. Отключись от Wi-Fi адаптера или включи мобильные данные.");
            return;
        }
        File f = new File(ctx.getCacheDir(), "update.apk");
        try {
            download(net, apkUrl, f);
            emit(false, "installing");
            PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            p.setAppPackageName(ctx.getPackageName());
            int id = pi.createSession(p);
            PackageInstaller.Session s = pi.openSession(id);
            try {
                OutputStream os = s.openWrite("update.apk", 0, f.length());
                InputStream is = new FileInputStream(f);
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                is.close();
                s.fsync(os);
                os.close();
                Intent cb = new Intent(ACTION).setPackage(ctx.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pend = PendingIntent.getBroadcast(ctx, id, cb, flags);
                s.commit(pend.getIntentSender());
            } finally {
                s.close();
            }
        } catch (Exception e) {
            emit(false, "error", "msg", "Не удалось установить: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    // ------------------------------------------------------------------ сеть

    /** Сеть, у которой есть проверенный интернет (мобильная или другой Wi-Fi), а не сеть адаптера. */
    @SuppressWarnings("deprecation")
    private Network internetNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network best = null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) continue;
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    best = n;
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) break;
                }
            }
            return best;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** GET с ручной обработкой перенаправлений (каждый запрос идёт через выбранную сеть). */
    private HttpURLConnection open(Network net, String url, boolean api) throws IOException {
        String cur = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) net.openConnection(new URL(cur));
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "ScannerOBD1");
            if (api) c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Сервер вернул перенаправление без адреса.");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            if (code == 404) {
                c.disconnect();
                throw new IOException("Релиз не найден (404). Репозиторий должен быть публичным.");
            }
            if (code == 403 || code == 429) {
                c.disconnect();
                throw new IOException("GitHub временно отказал (" + code + "). Попробуй позже.");
            }
            if (code != 200) {
                c.disconnect();
                throw new IOException("Ответ сервера: " + code);
            }
            return c;
        }
        throw new IOException("Слишком много перенаправлений.");
    }

    private byte[] httpGet(Network net, String url, boolean api) throws IOException {
        HttpURLConnection c = open(net, url, api);
        try {
            InputStream is = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            return bo.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private void download(Network net, String url, File dest) throws IOException {
        HttpURLConnection c = open(net, url, false);
        try {
            long total = c.getContentLength() > 0 ? c.getContentLength() : apkSize;
            InputStream is = c.getInputStream();
            FileOutputStream os = new FileOutputStream(dest);
            byte[] buf = new byte[65536];
            long got = 0;
            int lastPct = -1;
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
                got += n;
                if (total > 0) {
                    int pct = (int) (got * 100 / total);
                    if (pct != lastPct && pct % 3 == 0) {
                        lastPct = pct;
                        emit(false, "downloading", "pct", pct);
                    }
                }
            }
            os.close();
            is.close();
            if (total > 0 && got < total) throw new IOException("Файл скачан не полностью.");
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ события для страницы

    private void emit(boolean silent, String state, Object... kv) {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("silent", silent);
            o.put("cur", currentCode());
            o.put("curName", currentName());
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            listener.onState(o);
        } catch (Exception ignored) {
        }
    }
}

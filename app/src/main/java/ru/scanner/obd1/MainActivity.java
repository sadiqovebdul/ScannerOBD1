package ru.scanner.obd1;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.content.pm.ActivityInfo;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Оболочка: WebView с интерфейсом (assets/index.html) и мост к адаптеру.
 * Опрос адаптера идёт в отдельном потоке, данные уходят в страницу через window.onBridgeData(...).
 */
public class MainActivity extends Activity {
    private static final int BG = 0xFF0C0E11;

    private WebView web;
    private volatile int generation = 0;
    private volatile boolean visible = true;
    private volatile Network wifiNet;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCb;
    private Updater updater;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        web = new WebView(this);
        web.setBackgroundColor(BG);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        updater = new Updater(this, new Updater.Listener() {
            @Override
            public void onState(JSONObject o) {
                final String js = "window.onUpdate&&window.onUpdate(" + o + ")";
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (web != null) web.evaluateJavascript(js, null);
                    }
                });
            }
        });
        updater.register();
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        bindWifi();
    }

    /**
     * Адаптер раздаёт Wi-Fi без интернета, и Android по умолчанию гонит трафик через мобильную сеть.
     * Привязываем процесс к Wi-Fi, чтобы соединение с 192.168.x.x шло именно через адаптер.
     */
    private void bindWifi() {
        try {
            cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    wifiNet = network;
                    cm.bindProcessToNetwork(network);
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(wifiNet)) {
                        wifiNet = null;
                        cm.bindProcessToNetwork(null);
                    }
                }
            };
            cm.requestNetwork(req, netCb);
        } catch (RuntimeException e) {
            // без привязки тоже может работать (если Wi-Fi стал сетью по умолчанию)
        }
    }

    private String gatewayIp() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            @SuppressWarnings("deprecation")
            DhcpInfo di = wm.getDhcpInfo();
            int g = di == null ? 0 : di.gateway;
            if (g == 0) return "";
            return (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "." + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void pollLoop(final int gen, final String ipSetting, final int port, final int unit) {
        ModbusClient mc = new ModbusClient();
        int[] regs = new int[ModbusClient.REGS_SIZE];
        String lastIp = "";
        boolean everOk = false;
        while (gen == generation) {
            String ip = ipSetting;
            if (ip == null || ip.isEmpty() || ip.equals("auto")) ip = gatewayIp();
            if (ip.isEmpty()) ip = "192.168.4.1";
            if (!ip.equals(lastIp)) {
                mc.setTarget(ip, port, unit);
                lastIp = ip;
            }
            boolean ok = mc.poll(regs);
            if (ok) everOk = true;
            if (gen != generation) break;
            push(ok, mc, ip, regs, everOk);
            try {
                Thread.sleep(ok ? 200 : 300);
            } catch (InterruptedException e) {
                break;
            }
        }
        mc.close();
    }

    private void push(boolean ok, ModbusClient mc, String ip, int[] regs, boolean everOk) {
        if (!visible) return;
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("wifi", wifiNet != null);
            o.put("tcp", mc.connected());
            o.put("ip", ip);
            o.put("fc", mc.functionCode());
            o.put("blk", mc.blockMode());
            o.put("okn", mc.okCount);
            o.put("errn", mc.errCount);
            o.put("err", mc.lastErr);
            o.put("seen", everOk);
            JSONArray r = new JSONArray();
            for (int a = ModbusClient.REG_FIRST; a < ModbusClient.REG_FIRST + ModbusClient.REG_COUNT; a++) r.put(regs[a]);
            o.put("r", r);
            final String js = "window.onBridgeData&&window.onBridgeData(" + o + ")";
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (web != null) web.evaluateJavascript(js, null);
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** Методы, доступные странице как window.Android.* */
    private class Bridge {
        @JavascriptInterface
        public void start(final String ip, final int port, final int unit) {
            final int gen = ++generation;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    pollLoop(gen, ip, port, unit);
                }
            }, "adapter-poll");
            t.setDaemon(true);
            t.start();
        }

        @JavascriptInterface
        public void stop() {
            generation++;
        }

        @JavascriptInterface
        public String gateway() {
            return gatewayIp();
        }

        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } catch (RuntimeException ignored) {
            }
        }

        /** Сохраняет текстовый файл в «Загрузки». Возвращает описание места или пустую строку при ошибке. */
        @JavascriptInterface
        public String saveFile(String name, String mime, String text) {
            try {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (u == null) return "";
                    OutputStream os = getContentResolver().openOutputStream(u);
                    if (os == null) return "";
                    os.write(bytes);
                    os.close();
                    return "Загрузки/" + name;
                } else {
                    File dir = getExternalFilesDir(null);
                    if (dir == null) return "";
                    File f = new File(dir, name);
                    FileOutputStream os = new FileOutputStream(f);
                    os.write(bytes);
                    os.close();
                    return f.getAbsolutePath();
                }
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }

        @JavascriptInterface
        public String version() {
            return updater.currentName();
        }

        @JavascriptInterface
        public void checkUpdate(boolean silent) {
            updater.check(silent);
        }

        @JavascriptInterface
        public void installUpdate() {
            updater.install();
        }

        /** mode: auto (по датчику), portrait, landscape, system (как в настройках телефона). */
        @JavascriptInterface
        public void setOrientation(final String mode) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    int o = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
                    if ("portrait".equals(mode)) o = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
                    else if ("landscape".equals(mode)) o = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                    else if ("system".equals(mode)) o = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
                    setRequestedOrientation(o);
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        if (web != null) web.onResume();
    }

    @Override
    protected void onPause() {
        visible = false;
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (web == null) {
            super.onBackPressed();
            return;
        }
        web.evaluateJavascript("(window.onBack?window.onBack():false)", new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if (!"true".equals(value)) finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        generation++;
        if (updater != null) updater.unregister();
        try {
            if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb);
            if (cm != null) cm.bindProcessToNetwork(null);
        } catch (RuntimeException ignored) {
        }
        if (web != null) {
            web.removeJavascriptInterface("Android");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}

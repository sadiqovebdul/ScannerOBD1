package ru.scanner.obd1;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.provider.Settings;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.RouteInfo;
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
import android.media.AudioManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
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
    /** 0 = данные ЭБУ (E1+TE2), 1 = диагностика (E1+TE1). */
    private volatile int wantMode = 0;
    private volatile int appliedMode = -1;
    private volatile boolean visible = true;
    static volatile boolean foreground = false;
    /** Когда последний раз адаптер ответил на опрос (для фоновых проверок: не мешать живой связи). */
    static volatile long lastOkAt = 0;
    private volatile Network wifiNet;
    private volatile Network cbNet;
    private volatile String phoneIp = "", gwIp = "";
    private final LinkedList<String> logLines = new LinkedList<String>();
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCb;
    private Updater updater;
    private final WidgetFeed wf = new WidgetFeed();
    private Voice voice;
    private AlertEngine alerts;
    private volatile boolean bgOn = true;
    private volatile boolean ovOn = false;
    private FloatingGauge overlay;
    private boolean pausedPoll = false;
    private volatile long lastGoodMs = 0, lastWidgetMs = 0;
    private volatile boolean infoOk = false;
    private volatile long infoMs = 0;
    private volatile int infoTries = 0, infoSkip = 0;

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
        voice = new Voice(this);
        alerts = new AlertEngine(voice);
        overlay = new FloatingGauge(getApplicationContext());
        loadWidgetCfg();
        if (ovOn) ObdService.start(this);
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        bindWifi();
        askLocalNetwork();
    }

    private boolean mediaAccess() {
        try {
            String s = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            return s != null && s.contains(getPackageName());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void loadWidgetCfg() {
        try {
            SharedPreferences p = getSharedPreferences("widget", MODE_PRIVATE);
            bgOn = p.getBoolean("bgOn", true);
            ovOn = p.getBoolean("ovOn", false);
            String j = p.getString("cfg", "");
            if (!j.isEmpty()) applyWidgetCfg(new JSONObject(j));
        } catch (Exception ignored) {
        }
    }

    private void applyWidgetCfg(JSONObject o) {
        wf.injCc = o.optDouble("injCc", wf.injCc);
        wf.fuelK = o.optDouble("fuelK", wf.fuelK);
        wf.thHot = o.optDouble("thHot", wf.thHot);
        wf.thDanger = o.optDouble("thDanger", wf.thDanger);
        wf.fahr = o.optInt("f", 0) == 1;
        wf.last = o.optString("last", "");
        if (alerts != null) alerts.configure(o);
        if (overlay != null) overlay.setThresholds(wf.thHot, wf.thDanger);
        if (voice != null) voice.setVolume(o.optInt("vv", 100) / 100f);
    }

    /** Уведомления нужны только чтобы показать, что приложение работает в фоне; спрашиваем один раз. */
    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            SharedPreferences p = getSharedPreferences("widget", MODE_PRIVATE);
            String perm = "android.permission.POST_NOTIFICATIONS";
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED && !p.getBoolean("notifAsked", false)) {
                p.edit().putBoolean("notifAsked", true).apply();
                requestPermissions(new String[]{perm}, 8);
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** Данные для виджета и уведомления: считаются здесь, даже когда страница свёрнута. */
    private void widgetPush(boolean ok, boolean everOk, int[] regs) {
        long now = System.currentTimeMillis();
        if (alerts != null) alerts.feed(now, ok, regs);
        if (ok) {
            wf.feed(regs);
            lastGoodMs = now;
        }
        if (ovOn && overlay != null) {
            if (ok) {
                double[] g = wf.gauge();
                overlay.push(g[0] > 0, g[1], g[2], g[3], g[4] > 0, wf.fahr);
            } else if (now - lastGoodMs > 3000) {
                overlay.push(false, 0, 0, 0, false, wf.fahr);
            }
        }
        if (now - lastWidgetMs < 1500) return;
        lastWidgetMs = now;
        int state = ok ? 1 : (everOk ? 2 : 0);
        Context c = getApplicationContext();
        ObdWidget.publish(c, wf.ectText(), wf.rpmText(), wf.speedText(), wf.consText(), wf.level(), state, lastGoodMs, wf.last);
        if (ok) ObdService.update(c, wf.summary());
    }

    /** Android 16+ может требовать разрешение на доступ к устройствам локальной сети (адаптер в их числе). */
    private void askLocalNetwork() {
        if (Build.VERSION.SDK_INT < 36) return;
        try {
            String p = "android.permission.ACCESS_LOCAL_NETWORK";
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{p}, 7);
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Адаптер раздаёт Wi-Fi без интернета, и Android по умолчанию гонит трафик через мобильную сеть.
     * Поэтому каждый сокет привязывается к сети Wi-Fi явно (Network.bindSocket), а процесс на всякий
     * случай ещё и привязывается к ней, когда система сообщает о сети.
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
                    cbNet = network;
                    cm.bindProcessToNetwork(network);
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(cbNet)) {
                        cbNet = null;
                        cm.bindProcessToNetwork(null);
                    }
                }
            };
            cm.requestNetwork(req, netCb);
        } catch (RuntimeException e) {
            // не страшно: сеть Wi-Fi ищем и без запроса
        }
    }

    /** Сеть Wi-Fi: из запроса системы, а если он не сработал, перебором подключённых сетей. */
    @SuppressWarnings("deprecation")
    private Network currentWifi() {
        Network n = cbNet;
        if (n != null) return n;
        try {
            if (cm == null) cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network x : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(x);
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return x;
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private void readNetInfo(Network n) {
        phoneIp = "";
        gwIp = "";
        try {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address) {
                        phoneIp = la.getAddress().getHostAddress();
                        break;
                    }
                }
                for (RouteInfo ri : lp.getRoutes()) {
                    if (ri.isDefaultRoute() && ri.getGateway() instanceof Inet4Address) {
                        String g = ri.getGateway().getHostAddress();
                        if (g != null && !g.equals("0.0.0.0")) {
                            gwIp = g;
                            break;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        if (gwIp.isEmpty()) gwIp = gatewayIp();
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

    // ---- журнал подключения (виден в Настройки → Диагностика связи)
    private synchronized void addLog(String s) {
        if (!logLines.isEmpty() && logLines.getLast().equals(s)) return;
        logLines.add(s);
        while (logLines.size() > 16) logLines.removeFirst();
    }

    private synchronized JSONArray logJson() {
        JSONArray a = new JSONArray();
        for (String l : logLines) a.put(l);
        return a;
    }

    private static String subnetOf(String ip) {
        if (ip == null) return null;
        int i = ip.lastIndexOf('.');
        return i > 0 ? ip.substring(0, i + 1) : null;
    }

    private List<String> candidates(String lastGood) {
        String sub = subnetOf(phoneIp);
        String[] raw = {lastGood, gwIp, "192.168.4.1", sub == null ? "" : sub + "1", sub == null ? "" : sub + "254",
                "192.168.1.1", "192.168.0.1", "192.168.4.2", "192.168.8.1", "192.168.43.1", "192.168.100.1", "192.168.2.1", "10.0.0.1"};
        List<String> out = new ArrayList<String>();
        for (String c : raw) {
            if (c == null || c.isEmpty() || c.equals(phoneIp) || out.contains(c)) continue;
            // имеет смысл только то, что лежит в подсети телефона (и шлюз)
            if (sub != null && !c.startsWith(sub) && !c.equals(gwIp)) continue;
            out.add(c);
        }
        return out;
    }

    private void pollLoop(final int gen, String ipSetting, final int port, final int unit) {
        final boolean manual = !(ipSetting == null || ipSetting.isEmpty() || ipSetting.equals("auto") || ipSetting.equals("авто"));
        final SharedPreferences prefs = getSharedPreferences("link", MODE_PRIVATE);
        final ModbusClient mc = new ModbusClient();
        final int[] regs = new int[ModbusClient.REGS_SIZE];
        final AdapterFinder.Cancel cancel = new AdapterFinder.Cancel() {
            @Override
            public boolean cancelled() {
                return gen != generation;
            }
        };
        final AdapterFinder.Log flog = new AdapterFinder.Log() {
            @Override
            public void line(String l) {
                addLog(l);
            }
        };
        appliedMode = -1;
        int modeTries = 0;
        String target = null;
        Network bound = null;
        boolean renewed = false;
        WifiManager.WifiLock wlock = null;
        try {
            WifiManager wmg = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wlock = wmg.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "obd1:link");
            wlock.setReferenceCounted(false);
            wlock.acquire();
        } catch (RuntimeException e) {
            wlock = null;
        }
        boolean everOk = false;
        int fails = 0;
        synchronized (this) {
            logLines.clear();
        }
        addLog(manual ? "Адрес задан вручную: " + ipSetting : "Автопоиск адаптера, порт " + port);
        while (gen == generation) {
            Network w = currentWifi();
            wifiNet = w;
            if (w == null) {
                if (bound != null) {
                    bound = null;
                    target = null;
                    mc.close();
                }
                addLog("Нет Wi-Fi: подключись к сети адаптера");
                push(false, mc, "", regs, everOk, false);
                if (!sleepMs(800)) break;
                continue;
            }
            if (!w.equals(bound)) {
                bound = w;
                final Network fw = w;
                mc.setBinder(new ModbusClient.SocketBinder() {
                    @Override
                    public void bind(Socket sock) throws IOException {
                        fw.bindSocket(sock);
                    }
                });
                readNetInfo(w);
                target = null;
                addLog("Wi-Fi: телефон " + (phoneIp.isEmpty() ? "?" : phoneIp) + ", шлюз " + (gwIp.isEmpty() ? "?" : gwIp));
            }
            if (target == null) {
                if (manual) {
                    target = ipSetting;
                } else {
                    push(false, mc, "", regs, everOk, true);
                    final Network fw2 = bound;
                    String found = AdapterFinder.find(candidates(prefs.getString("lastGood", "")), subnetOf(phoneIp), port,
                            new ModbusClient.SocketBinder() {
                                @Override
                                public void bind(Socket sock) throws IOException {
                                    fw2.bindSocket(sock);
                                }
                            }, flog, cancel);
                    if (gen != generation) break;
                    if (found == null) {
                        addLog("Адаптер не найден. Включено ли зажигание? Закрыт ли Virtuino?");
                        if (!sleepMs(1200)) break;
                        continue;
                    }
                    target = found;
                }
                mc.setTarget(target, port, unit);
                infoOk = false; infoTries = 0; infoSkip = 0;
                appliedMode = -1;
                fails = 0;
            }
            boolean ok = mc.poll(regs);
            if (gen != generation) break;
            if (ok && (!infoOk && infoTries < 3 && ++infoSkip >= 5 || infoOk && System.currentTimeMillis() - infoMs > 10000)) {
                infoSkip = 0;
                infoTries++;
                if (mc.readInfo(regs)) { infoOk = true; infoMs = System.currentTimeMillis(); }
            }
            if (mc.connected() || ok) {
                int wm = wantMode;
                if (appliedMode != wm) {
                    boolean w1 = wm == 0 ? mc.writeCoil(12, false) : mc.writeCoil(14, false);
                    boolean w2 = wm == 0 ? mc.writeCoil(14, true) : mc.writeCoil(12, true);
                    if (w1 && w2) {
                        appliedMode = wm;
                        modeTries = 0;
                        addLog(wm == 0 ? "Режим: данные ЭБУ (E1+TE2)" : "Режим: диагностика (E1+TE1)");
                    } else {
                        addLog("Не удалось переключить режим: " + mc.lastErr);
                        if (++modeTries >= 3) { appliedMode = wm; modeTries = 0; }
                    }
                }
            }
            if (ok) {
                fails = 0;
                renewed = false;
                lastOkAt = System.currentTimeMillis();
                if (!everOk) {
                    everOk = true;
                    addLog("Данные идут: " + target + ", функция " + mc.functionCode() + (mc.blockMode() ? ", блоком" : ", по одному"));
                    if (!manual) prefs.edit().putString("lastGood", target).apply();
                }
            } else {
                fails++;
                if (!mc.lastErr.isEmpty()) addLog(mc.lastErr);
                if (fails == 4 && System.currentTimeMillis() - diagAt > 30000) {
                    diagAt = System.currentTimeMillis();
                    diagnose(w, target != null ? target : "192.168.4.1");
                }
                if (fails >= 6 && !renewed && w != null) {
                    // Wi-Fi «подключён», а данных нет: перезапрашиваем сеть у системы и привязываем сокеты заново
                    renewed = true;
                    addLog("Связь пропала при живом Wi-Fi: переподключаю сокеты");
                    renewWifi();
                    bound = null;
                    mc.close();
                }
                if (!manual && fails >= 12) {
                    addLog("Нет данных от " + target + ", ищу заново");
                    target = null;
                    fails = 0;
                    mc.close();
                }
            }
            push(ok, mc, target == null ? "" : target, regs, everOk, target == null);
            if (!sleepMs(ok ? 200 : 300)) break;
        }
        mc.close();
        if (wlock != null) {
            try { if (wlock.isHeld()) wlock.release(); } catch (RuntimeException ignored) { }
        }
    }

    private volatile long diagAt;

    /** Одной строкой в журнал: что в этот момент с сетью телефона и отвечает ли адаптер на портах 502 и 80. */
    private void diagnose(final Network w, String ip) {
        try {
            StringBuilder sb = new StringBuilder("Диагностика: ");
            Network act = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities ac = act == null ? null : cm.getNetworkCapabilities(act);
            sb.append("основная сеть — ");
            sb.append(ac == null ? "нет" : ac.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : ac.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "мобильная" : "другая");
            NetworkCapabilities wc = cm == null ? null : cm.getNetworkCapabilities(w);
            if (wc != null) sb.append(", у Wi-Fi интернет-проверка ").append(wc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "пройдена" : "не пройдена");
            try {
                WifiManager wmg = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                int rssi = wmg.getConnectionInfo().getRssi();
                if (rssi > -127 && rssi < 0) sb.append(", сигнал ").append(rssi).append(" дБм");
            } catch (RuntimeException ignored) {
            }
            ModbusClient.SocketBinder b = new ModbusClient.SocketBinder() {
                @Override public void bind(Socket sock) throws IOException { w.bindSocket(sock); }
            };
            String p502 = ModbusClient.probe(ip, 502, 1200, b);
            String p80 = ModbusClient.probe(ip, 80, 1200, b);
            sb.append("; адаптер ").append(ip).append(": порт 502 — ").append(p502 == null ? "открыт" : p502);
            sb.append(", порт 80 — ").append(p80 == null ? "открыт" : p80);
            addLog(sb.toString());
            if (p502 != null && p80 == null) addLog("Адаптер включён, но порт данных завис: выключите и включите зажигание");
            else if (p502 != null && p80 != null) addLog("Адаптер не отвечает совсем: проверьте питание адаптера и сигнал Wi-Fi");
        } catch (RuntimeException e) {
            addLog("Диагностика не удалась: " + e);
        }
    }

    /** Отпускает и заново запрашивает сеть Wi-Fi: помогает, когда система «забыла» про сеть без интернета. */
    private void renewWifi() {
        try {
            if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb);
        } catch (RuntimeException ignored) {
        }
        cbNet = null;
        try {
            if (cm != null) cm.bindProcessToNetwork(null);
        } catch (RuntimeException ignored) {
        }
        bindWifi();
    }

    private static boolean sleepMs(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private void push(boolean ok, ModbusClient mc, String ip, int[] regs, boolean everOk, boolean search) {
        widgetPush(ok, everOk, regs);
        if (!visible) return;
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("wifi", wifiNet != null);
            o.put("tcp", mc.connected());
            o.put("ip", ip);
            o.put("search", search);
            o.put("phone", phoneIp);
            o.put("gw", gwIp);
            o.put("fc", mc.functionCode());
            o.put("blk", mc.blockMode());
            o.put("okn", mc.okCount);
            o.put("errn", mc.errCount);
            o.put("err", mc.lastErr);
            o.put("seen", everOk);
            o.put("mode", wantMode);
            o.put("modeOk", appliedMode == wantMode);
            o.put("log", logJson());
            JSONArray r = new JSONArray();
            for (int a = ModbusClient.REG_FIRST; a < ModbusClient.REG_FIRST + ModbusClient.REG_COUNT; a++) r.put(regs[a]);
            o.put("r", r);
            if (infoOk) {
                JSONArray x = new JSONArray();
                for (int a = 0; a < 3; a++) x.put(regs[a]);
                for (int a = 16; a < 28; a++) x.put(regs[a]);
                o.put("ix", x);
            }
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
        /** Настройки для виджета (производительность форсунок, поправка, пороги, последняя поездка). */
        @JavascriptInterface
        public void widgetCfg(String json) {
            try {
                JSONObject o = new JSONObject(json);
                applyWidgetCfg(o);
                getSharedPreferences("widget", MODE_PRIVATE).edit().putString("cfg", json).apply();
            } catch (Exception ignored) {
            }
        }

        /** Журнал последних голосовых предупреждений (для диагностики ложных срабатываний). */
        @JavascriptInterface
        public String voiceLog() {
            return alerts == null ? "" : alerts.logText();
        }

        /** Проверка голоса: говорит тестовую фразу, возвращает true, если синтезатор готов. */
        @JavascriptInterface
        public boolean voiceTest() {
            if (voice == null || !voice.isReady()) return false;
            voice.say("Голосовые предупреждения включены", true);
            return true;
        }

        /** Кнопки музыки: шлёт медиа-клавишу тому плееру, который сейчас играет (Spotify и др.). cmd: prev | play | next. */
        @JavascriptInterface
        public boolean media(String cmd) {
            int code;
            if ("prev".equals(cmd)) code = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            else if ("next".equals(cmd)) code = KeyEvent.KEYCODE_MEDIA_NEXT;
            else if ("play".equals(cmd)) code = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            else return false;
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return false;
                long t = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(t, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0));
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /** Фоновая работа: служба переднего плана держит приложение живым, пока оно свёрнуто. */
        @JavascriptInterface
        public void setBackground(final boolean on) {
            bgOn = on;
            getSharedPreferences("widget", MODE_PRIVATE).edit().putBoolean("bgOn", on).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (on) {
                        askNotifications();
                        ObdService.start(MainActivity.this);
                    } else if (!ovOn) {
                        ObdService.stop(MainActivity.this);
                    }
                }
            });
        }

        /** Мини-табло поверх других приложений. Возвращает on / perm (нужно разрешение) / off. */
        @JavascriptInterface
        public String overlay(final boolean on) {
            ovOn = on;
            getSharedPreferences("widget", MODE_PRIVATE).edit().putBoolean("ovOn", on).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (on) {
                        if (!FloatingGauge.canDraw(MainActivity.this)) {
                            FloatingGauge.askPermission(MainActivity.this);
                        } else {
                            askNotifications();
                            ObdService.start(MainActivity.this);
                        }
                    } else {
                        if (overlay != null) overlay.hide();
                        if (!bgOn) ObdService.stop(MainActivity.this);
                    }
                }
            });
            return overlayState();
        }

        @JavascriptInterface
        public String overlayState() {
            if (!ovOn) return "off";
            return FloatingGauge.canDraw(MainActivity.this) ? "on" : "perm";
        }

        /** Размер табло: 0 малый, 1 средний, 2 большой. */
        @JavascriptInterface
        public void overlaySize(final int idx) {
            runOnUiThread(new Runnable() {
                @Override public void run() { if (overlay != null) overlay.setSize(idx); }
            });
        }

        @JavascriptInterface
        public int overlaySizeGet() {
            return overlay == null ? 1 : overlay.sizeIndex();
        }

        /** Открывать приложение при подключении к Wi-Fi адаптера. on / notify (только уведомление, нет разрешения поверх окон) / off. */
        @JavascriptInterface
        public String autoOpen(boolean on) {
            AutoOpenReceiver.setEnabled(getApplicationContext(), on);
            if (on) askNotifications();
            return autoOpenState();
        }

        @JavascriptInterface
        public String autoOpenState() {
            if (!AutoOpenReceiver.enabled(getApplicationContext())) return "off";
            return FloatingGauge.canDraw(MainActivity.this) ? "on" : "notify";
        }

        /** Что играет сейчас: {"a":доступ выдан,"t":название,"r":исполнитель,"p":играет}. Название видно только с доступом к уведомлениям. */
        @JavascriptInterface
        public String mediaInfo() {
            JSONObject o = new JSONObject();
            try {
                boolean acc = mediaAccess();
                o.put("a", acc);
                if (acc) {
                    MediaSessionManager m = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
                    java.util.List<MediaController> l = m.getActiveSessions(new ComponentName(MainActivity.this, MediaListener.class));
                    MediaController pick = null;
                    for (MediaController c : l) {
                        PlaybackState st = c.getPlaybackState();
                        if (st != null && st.getState() == PlaybackState.STATE_PLAYING) { pick = c; break; }
                    }
                    if (pick == null && !l.isEmpty()) pick = l.get(0);
                    if (pick != null) {
                        MediaMetadata md = pick.getMetadata();
                        PlaybackState st = pick.getPlaybackState();
                        if (md != null) {
                            String t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                            String r = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                            o.put("t", t == null ? "" : t);
                            o.put("r", r == null ? "" : r);
                        }
                        o.put("p", st != null && st.getState() == PlaybackState.STATE_PLAYING);
                    }
                }
            } catch (Throwable e) {
                // нет сессий или система отказала: просто без названия
            }
            return o.toString();
        }

        /** Открывает системный экран «Доступ к уведомлениям», где нужно включить приложение. */
        @JavascriptInterface
        public void mediaAccessOpen() {
            try {
                Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (RuntimeException ignored) {
            }
        }

        @JavascriptInterface
        public void setMode(int m) {
            wantMode = m == 1 ? 1 : 0;
        }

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
                    ObdService.stop(MainActivity.this);
                    finish();
                }
            });
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        ClipboardManager c = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (c != null) c.setPrimaryClip(ClipData.newPlainText("Сканер OBD-1", text));
                    } catch (RuntimeException ignored) {
                    }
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
        foreground = true;
        if (overlay != null) { overlay.hide(); overlay.resetDismiss(); }
        if (ovOn && FloatingGauge.canDraw(this)) ObdService.start(this);
        if (web != null) web.onResume();
        if (pausedPoll) {
            pausedPoll = false;
            if (web != null) web.evaluateJavascript("window.startSource&&startSource()", null);
        }
    }

    @Override
    protected void onPause() {
        visible = false;
        foreground = false;
        if (web != null) web.onPause();
        // без фоновой работы система всё равно заморозит приложение: не опрашиваем и не говорим в свёрнутом виде
        if (ovOn && overlay != null && !isFinishing() && FloatingGauge.canDraw(this)) overlay.show();
        if (!((bgOn || ovOn) && ObdService.isRunning()) && !isFinishing()) {
            generation++;
            pausedPoll = true;
            ObdWidget.markStale(getApplicationContext());
        }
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
                if ("true".equals(value)) return;
                if ((bgOn || ovOn) && ObdService.isRunning()) moveTaskToBack(true);
                else finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        generation++;
        if (overlay != null) overlay.hide();
        ObdService.stop(this);
        ObdWidget.markStale(getApplicationContext());
        if (voice != null) voice.shutdown();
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

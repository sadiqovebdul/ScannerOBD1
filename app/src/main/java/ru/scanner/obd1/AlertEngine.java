package ru.scanner.obd1;

import org.json.JSONObject;

/**
 * Правила голосовых предупреждений. Не зависит от Android: получает регистры адаптера на каждом опросе
 * (в том числе когда приложение свёрнуто) и говорит через {@link Speaker}.
 */
public final class AlertEngine {
    public interface Speaker {
        void say(String text, boolean urgent);
    }

    public volatile boolean on = true, evTemp = true, evKnock = true, evDtc = true, evWarm = true, evCut = false, evLink = true;
    public volatile double thHot = 100, thDanger = 108, thWarm = 70, thCut = 5500;

    private final Speaker sp;
    private boolean init, hot, warm, knock, dtc, lostSaid, seen;
    private long tOk, tDanger, tKnock, tDtc, tCut, tRun;
    private long hotSince, dangerSince, kSince, dSince, coldSince;
    private final int[] ectBuf = new int[3];
    private int ectN;
    private final java.util.ArrayList<String> log = new java.util.ArrayList<String>();

    public AlertEngine(Speaker sp) {
        this.sp = sp;
    }

    public void configure(JSONObject o) {
        on = o.optInt("voice", on ? 1 : 0) == 1;
        evTemp = o.optInt("vt", evTemp ? 1 : 0) == 1;
        evKnock = o.optInt("vk", evKnock ? 1 : 0) == 1;
        evDtc = o.optInt("vd", evDtc ? 1 : 0) == 1;
        evWarm = o.optInt("vw", evWarm ? 1 : 0) == 1;
        evCut = o.optInt("vx", evCut ? 1 : 0) == 1;
        evLink = o.optInt("vl", evLink ? 1 : 0) == 1;
        thHot = o.optDouble("thHot", thHot);
        thDanger = o.optDouble("thDanger", thDanger);
        thWarm = o.optDouble("thWarm", thWarm);
        thCut = o.optDouble("thCut", thCut);
    }

    /** Последние сказанные фразы с контекстом: чтобы разбирать ложные срабатывания. */
    public synchronized String logText() {
        StringBuilder b = new StringBuilder();
        for (String l : log) b.append(l).append('\n');
        return b.toString();
    }

    private void say(long now, String text, boolean urgent, double ect, int rpm) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date(now));
        log.add(t + " " + text + " (ОЖ " + Math.round(ect) + "°, " + rpm + " об/мин)");
        while (log.size() > 30) log.remove(0);
        sp.say(text, urgent);
    }

    /** Медиана трёх последних значений датчика ОЖ: одиночный сбой в потоке данных не должен ничего включать. */
    private int medianEct(int v) {
        if (ectN < 3) ectBuf[ectN++] = v;
        else { ectBuf[0] = ectBuf[1]; ectBuf[1] = ectBuf[2]; ectBuf[2] = v; }
        if (ectN < 3) return v;
        int a = ectBuf[0], b = ectBuf[1], c = ectBuf[2];
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    /** @param ok пришёл ли свежий ответ адаптера; regs индексируются адресом Modbus (3..14). */
    public synchronized void feed(long now, boolean ok, int[] regs) {
        if (!on) return;
        if (!ok) {
            if (seen && !lostSaid && now - tOk > 6000 && tRun != 0 && now - tRun < 30000) {   // только если двигатель только что работал
                lostSaid = true;
                init = false;
                if (evLink) say(now, "Связь с адаптером потеряна", true, 0, 0);
            }
            return;
        }
        boolean alive = false;
        for (int a = ModbusClient.REG_FIRST; a < ModbusClient.REG_FIRST + ModbusClient.REG_COUNT; a++) if (regs[a] != 0) alive = true;
        tOk = now;
        seen = true;
        lostSaid = false;
        if (!alive) {
            init = false;
            ectN = 0;
            return;
        }
        double ect = WidgetFeed.ectFromRaw(medianEct(regs[8]));
        int rpm = regs[6] * 25;
        if (rpm >= 300) tRun = now;
        boolean k = (regs[13] & 0x10) != 0;
        boolean d = (regs[14] & 0x80) != 0;
        if (!init) {
            init = true;
            dtc = d;
            knock = k;
            warm = false;
            coldSince = ect < thWarm - 5 ? now : 0;
            hot = ect >= thHot;
            kSince = dSince = hotSince = dangerSince = 0;
            return;
        }
        if (evTemp) {
            if (ect >= thDanger) {
                if (dangerSince == 0) dangerSince = now;
                if (now - dangerSince >= 2000) {              // не мгновенный выброс, а держится больше 2 секунд
                    hot = true;
                    if (tDanger == 0 || now - tDanger >= 20000) {
                        tDanger = now;
                        say(now, "Перегрев двигателя. Остановитесь", true, ect, rpm);
                    }
                }
            } else {
                dangerSince = 0;
                if (ect < thDanger - 3) tDanger = 0;
                if (ect >= thHot) {
                    if (hotSince == 0) hotSince = now;
                    if (!hot && now - hotSince >= 2000) {
                        hot = true;
                        say(now, "Высокая температура двигателя", false, ect, rpm);
                    }
                } else {
                    hotSince = 0;
                    if (ect < thHot - 3) hot = false;
                }
            }
        }
        if (k) { if (kSince == 0) kSince = now; } else { kSince = 0; knock = false; }
        if (k && !knock && now - kSince >= 700) {             // флаг держится дольше одного кадра
            knock = true;
            if (evKnock && now - tKnock >= 30000) {
                tKnock = now;
                say(now, "Детонация", false, ect, rpm);
            }
        }
        if (d) { if (dSince == 0) dSince = now; } else { dSince = 0; dtc = false; }
        if (d && !dtc && now - dSince >= 700) {
            dtc = true;
            if (evDtc && now - tDtc >= 60000) {
                tDtc = now;
                say(now, "Загорелась лампа Check Engine. ЭБУ записал ошибку", true, ect, rpm);
            }
        }
        // «прогрет» только после того, как двигатель был холодным не меньше 10 секунд подряд
        if (ect < thWarm - 5) {
            if (coldSince == 0) coldSince = now;
            if (now - coldSince >= 10000) warm = true;
        } else {
            coldSince = 0;
        }
        if (ect >= thWarm) {
            if (evWarm && warm) say(now, "Двигатель прогрет", false, ect, rpm);
            warm = false;
        }
        if (evCut && rpm >= thCut && now - tCut >= 8000) {
            tCut = now;
            say(now, "Высокие обороты", false, ect, rpm);
        }
    }
}

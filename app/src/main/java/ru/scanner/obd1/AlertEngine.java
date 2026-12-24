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
    private boolean init, hot, warm, knock, dtc, lostSaid;
    private long tOk, tDanger, tKnock, tDtc, tCut, tRun;
    private boolean seen;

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

    /** @param ok пришёл ли свежий ответ адаптера; regs индексируются адресом Modbus (3..14). */
    public synchronized void feed(long now, boolean ok, int[] regs) {
        if (!on) return;
        if (!ok) {
            if (seen && !lostSaid && now - tOk > 6000 && tRun != 0 && now - tRun < 30000) {   // только если двигатель только что работал
                lostSaid = true;
                init = false;
                if (evLink) sp.say("Связь с адаптером потеряна", true);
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
            return;
        }
        double ect = WidgetFeed.ectFromRaw(regs[8]);
        int rpm = regs[6] * 25;
        if (rpm >= 300) tRun = now;
        boolean k = (regs[13] & 0x10) != 0;
        boolean d = (regs[14] & 0x80) != 0;
        if (!init) {
            init = true;
            dtc = d;
            knock = k;
            warm = ect < thWarm - 5;
            hot = ect >= thHot;
            return;
        }
        if (evTemp) {
            if (ect >= thDanger) {
                hot = true;
                if (now - tDanger >= 20000 || tDanger == 0) {
                    tDanger = now;
                    sp.say("Перегрев двигателя. Остановитесь", true);
                }
            } else {
                if (ect < thDanger - 3) tDanger = 0;
                if (ect >= thHot) {
                    if (!hot) {
                        hot = true;
                        sp.say("Высокая температура двигателя", false);
                    }
                } else if (ect < thHot - 3) {
                    hot = false;
                }
            }
        }
        if (evKnock && k && !knock && now - tKnock >= 30000) {
            tKnock = now;
            sp.say("Детонация", false);
        }
        knock = k;
        if (evDtc && d && !dtc && now - tDtc >= 60000) {
            tDtc = now;
            sp.say("Загорелась лампа Check Engine. ЭБУ записал ошибку", true);
        }
        dtc = d;
        if (evWarm && warm && ect >= thWarm) sp.say("Двигатель прогрет", false);
        if (ect >= thWarm) warm = false;
        else if (ect < thWarm - 5) warm = true;
        if (evCut && rpm >= thCut && now - tCut >= 8000) {
            tCut = now;
            sp.say("Высокие обороты", false);
        }
    }
}

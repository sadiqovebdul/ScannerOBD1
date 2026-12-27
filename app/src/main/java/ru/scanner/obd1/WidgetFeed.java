package ru.scanner.obd1;

import java.util.Locale;

/**
 * Живые значения для виджета и уведомления. Считаются прямо из регистров адаптера, без страницы:
 * так виджет обновляется, даже когда приложение свёрнуто и страница на паузе.
 * Формулы те же, что в интерфейсе (ui/scanner.html). Без зависимостей от Android.
 */
public final class WidgetFeed {
    // Настройки приходят со страницы (Android.widgetCfg), пока страницы нет, используются эти.
    public volatile double injCc = 170, fuelK = 100, thHot = 100, thDanger = 108;
    public volatile boolean fahr = false;
    public volatile String last = "";

    private final int[] ectBuf = new int[3];
    private int ectN;
    private boolean alive, init;
    private int rpm, speed, ectRaw;
    private double ect, emaCc, emaSpd;

    /** Регистры 3..14 лежат по своим адресам (индекс = адрес Modbus). */
    public synchronized void feed(int[] r) {
        boolean al = false;
        for (int a = ModbusClient.REG_FIRST; a < ModbusClient.REG_FIRST + ModbusClient.REG_COUNT; a++) if (r[a] != 0) al = true;
        alive = al;
        double inj = r[3] * 0.125;
        rpm = r[6] * 25;
        ectRaw = medianEct(r[8]);
        ect = ectFromRaw(ectRaw);
        speed = r[10];
        double cc = rpm >= 500 ? (injCc / 60.0) * (inj / 1000.0) * (rpm / 120.0) * 4 * (fuelK / 100.0) : 0;
        if (!init) {
            init = true;
            emaCc = cc;
            emaSpd = speed;
        } else {
            emaCc += 0.15 * (cc - emaCc);
            emaSpd += 0.15 * (speed - emaSpd);
        }
    }

    private int medianEct(int v) {
        if (ectN < 3) ectBuf[ectN++] = v;
        else { ectBuf[0] = ectBuf[1]; ectBuf[1] = ectBuf[2]; ectBuf[2] = v; }
        if (ectN < 3) return v;
        int a = ectBuf[0], b = ectBuf[1], c = ectBuf[2];
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    public static double ectFromRaw(int v) {
        if (v >= 244) return v * 7.843 - 1784.0;
        if (v >= 238) return v * 3.565 - 745.455;
        if (v >= 229) return v * 2.179 - 416.667;
        if (v >= 211) return v * 1.153 - 182.941;
        if (v >= 181) return v * 0.665 - 80.0;
        if (v >= 135) return v * 0.436 - 38.667;
        if (v >= 82) return v * 0.377 - 30.769;
        if (v >= 40) return v * 0.467 - 38.095;
        if (v >= 16) return v * 0.834 - 52.340;
        if (v >= 6) return v * 2.064 - 70.526;
        return -61.0;
    }

    public synchronized String ectText() {
        if (!alive || ectRaw < 6) return "--";
        long v = Math.round(fahr ? ect * 9 / 5 + 32 : ect);
        return v + (fahr ? "°F" : "°C");
    }

    public synchronized String rpmText() {
        return alive ? String.valueOf(rpm) : "--";
    }

    public synchronized String speedText() {
        return alive ? String.valueOf(speed) : "--";
    }

    /** л/100 км в движении, л/ч на месте. */
    public synchronized String consText() {
        if (!alive || rpm < 500) return "--";
        double lph = emaCc * 3.6;
        if (emaSpd >= 5) return String.format(Locale.US, "%.1f", lph / emaSpd * 100);
        return String.format(Locale.US, "%.1f л/ч", lph);
    }

    /** 0 норма, 1 горячо, 2 перегрев. */
    public synchronized int level() {
        if (!alive || ectRaw < 6) return 0;
        if (ect >= thDanger) return 2;
        if (ect >= thHot) return 1;
        return 0;
    }

    /** Значения для мини-табло поверх приложений: {жив (0/1), обороты, скорость, ОЖ в °C, ОЖ читается (0/1)}. */
    public synchronized double[] gauge() {
        return new double[]{alive ? 1 : 0, rpm, speed, ect, ectRaw >= 6 ? 1 : 0};
    }

    public synchronized String summary() {
        return "ОЖ " + ectText() + " · " + rpmText() + " об/мин" + ("--".equals(consText()) ? "" : " · " + consText());
    }
}

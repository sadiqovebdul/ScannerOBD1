package ru.scanner.obd1;

/**
 * Рисунок мини-табло поверх других приложений: слева большой круг (шкала оборотов, посередине скорость
 * электронными цифрами, снизу km/h), справа малый круг (температура ОЖ, шкала и подпись C°).
 * Чистая геометрия без Android: рисует через {@link Gfx}, поэтому её можно проверить на обычной Java.
 */
public final class GaugeRenderer {
    /** Ширина относительно высоты. */
    public static final float ASPECT = 1.58f;

    public interface Gfx {
        void fillCircle(float cx, float cy, float r, int argb);

        void strokeCircle(float cx, float cy, float r, float stroke, int argb);

        /** Дуга без скруглённых концов. Углы в градусах, 0 = направо, по часовой стрелке. */
        void strokeArc(float cx, float cy, float r, float startDeg, float sweepDeg, float stroke, int argb);

        void fillPoly(float[] xy, int argb);

        /** Текст по центру по горизонтали, baseline = нижняя линия букв. */
        void text(String s, float cx, float baseline, float size, int argb, boolean bold);
    }

    /** Что показывать. rpm и ectC уже сглажены вызывающим (плавное наполнение шкалы). */
    public static final class State {
        public boolean alive;
        public boolean ectOk;
        public boolean fahr;
        public double rpm;
        public double speed;
        public double ectC;
    }

    public static final double RPM_MAX = 7000;
    public static final double T_MIN = 40;

    private static final int CYAN = 0xFF3DF0FF;
    private static final int CYAN_DIM = 0xFF2A93A0;
    private static final int GREEN = 0xFF3DDC57;
    private static final int YELLOW = 0xFFFFD21F;
    private static final int RED = 0xFFFF3B30;
    private static final int BLUE = 0xFF2D9CFF;
    private static final int TEAL = 0xFF55E0C0;
    private static final int DISC = 0xB30B1218;
    private static final int RIM = 0x40FFFFFF;

    private static final float START = 135f, SWEEP = 270f;
    private static final int SEGS = 90;

    /** Пороги температуры берутся из настроек приложения. */
    public double thHot = 100, thDanger = 108;

    public void draw(Gfx g, float w, float h, State s) {
        float d = h;
        // малый круг (температура) рисуется первым: большой частично перекрывает его
        float r2 = 0.30f * d, cx2 = w - r2 - 0.01f * d, cy2 = 0.62f * d;
        disc(g, cx2, cy2, r2, d);
        double tMax = thDanger + 6;
        double tf = s.alive && s.ectOk ? clamp01((s.ectC - T_MIN) / (tMax - T_MIN)) : 0;
        Colors tc = new TempColor(tMax);
        ticks(g, cx2, cy2, 0.283f * d, 0.036f * d, 20, 5, tf, tc, 0.006f * d);
        arc(g, cx2, cy2, 0.212f * d, 0.042f * d, tf, tc);
        String tt = s.alive && s.ectOk ? String.valueOf(Math.round(s.fahr ? s.ectC * 9 / 5 + 32 : s.ectC)) : "--";
        int tcol = s.alive && s.ectOk ? CYAN : CYAN_DIM;
        g.text(tt, cx2, cy2 + 0.035f * d, 0.15f * d, tcol, true);
        g.text(s.fahr ? "F\u00B0" : "C\u00B0", cx2, cy2 + 0.135f * d, 0.082f * d, CYAN_DIM, true);

        // большой круг (обороты и скорость)
        float cx = 0.5f * d, cy = 0.5f * d;
        disc(g, cx, cy, 0.49f * d, d);
        double rf = s.alive ? clamp01(s.rpm / RPM_MAX) : 0;
        ticks(g, cx, cy, 0.462f * d, 0.05f * d, 56, 8, rf, RPM_COLOR, 0.008f * d);
        arc(g, cx, cy, 0.372f * d, 0.058f * d, rf, RPM_COLOR);
        String sp = s.alive ? String.valueOf(Math.min(999, Math.max(0, Math.round(s.speed)))) : "--";
        int col = s.alive ? CYAN : CYAN_DIM;
        // «погасшие» сегменты 888 под цифрами, как на настоящем приборном ЖК
        if (s.alive) sevenSeg(g, "888", cx, cy - 0.05f * d, 0.30f * d, 0.15f * d, 0.04f * d, 0x1426E0F0, false);
        // цифры прижаты вправо в трёх разрядах, как на настоящем ЖК
        String slots = s.alive ? ("   " + sp).substring(sp.length()) : sp;
        sevenSeg(g, slots, cx, cy - 0.05f * d, 0.30f * d, 0.15f * d, 0.04f * d, col, s.alive);
        g.text("km/h", cx, cy + 0.285f * d, 0.075f * d, CYAN_DIM, true);
    }

    /** Тёмный круг с мягким объёмом: ступенчатый радиальный градиент, обод и блик сверху. */
    private static void disc(Gfx g, float cx, float cy, float r, float d) {
        g.fillCircle(cx, cy, r + 0.012f * d, 0x55000000);                 // тень
        g.fillCircle(cx, cy, r, 0xEC06090D);
        int steps = 14;
        for (int i = 1; i <= steps; i++) {
            double f = i / (double) steps;
            int c = mix(0xFF1D2A38, 0xFF070B10, f);
            g.fillCircle(cx - 0.03f * r * (float) (1 - f), cy - 0.05f * r * (float) (1 - f), r * (float) (1 - f * 0.92) + 0.02f * r, (0xEC << 24) | (c & 0xFFFFFF));
        }
        g.strokeCircle(cx, cy, r - 0.006f * d, 0.012f * d, 0x3AFFFFFF);   // светлый обод
        g.strokeCircle(cx, cy, r - 0.016f * d, 0.006f * d, 0x66000000);
        g.strokeArc(cx, cy, r - 0.04f * d, 215f, 110f, 0.012f * d, 0x16FFFFFF); // блик
    }

    /** Риски по дуге: наполненные подсвечиваются цветом шкалы, остальные тусклые. */
    private static void ticks(Gfx g, float cx, float cy, float rOut, float major, int count, int every, double fill, Colors c, float thick) {
        for (int i = 0; i <= count; i++) {
            double pos = i / (double) count;
            boolean big = i % every == 0;
            float len = big ? major : major * 0.55f;
            double ang = Math.toRadians(START + pos * SWEEP);
            float ca = (float) Math.cos(ang), sa = (float) Math.sin(ang);
            float x0 = cx + ca * rOut, y0 = cy + sa * rOut, x1 = cx + ca * (rOut - len), y1 = cy + sa * (rOut - len);
            float nx = -sa * thick * (big ? 0.75f : 0.45f), ny = ca * thick * (big ? 0.75f : 0.45f);
            int col = pos <= fill + 1e-6 && fill > 0.002 ? (0xFF000000 | (c.at(pos) & 0xFFFFFF)) : (big ? 0x66FFFFFF : 0x33FFFFFF);
            g.fillPoly(new float[]{x0 + nx, y0 + ny, x0 - nx, y0 - ny, x1 - nx, y1 - ny, x1 + nx, y1 + ny}, col);
        }
    }

    private interface Colors {
        int at(double pos);
    }

    private static final Colors RPM_COLOR = new Colors() {
        @Override public int at(double p) {
            if (p < 0.55) return GREEN;
            if (p < 0.65) return mix(GREEN, YELLOW, (p - 0.55) / 0.10);
            if (p < 0.80) return YELLOW;
            if (p < 0.88) return mix(YELLOW, RED, (p - 0.80) / 0.08);
            return RED;
        }
    };

    /** Голубой, затем жёлтый, затем красный: цвет зависит от самой температуры в этой точке шкалы. */
    private final class TempColor implements Colors {
        private final double tMax;

        TempColor(double tMax) { this.tMax = tMax; }

        @Override public int at(double p) {
            double t = T_MIN + p * (tMax - T_MIN);
            if (t < 75) return BLUE;
            if (t < 83) return mix(BLUE, TEAL, (t - 75) / 8.0);
            if (t < 92) return mix(TEAL, YELLOW, (t - 83) / 9.0);
            if (t < thHot) return YELLOW;
            if (t < thHot + 6) return mix(YELLOW, RED, (t - thHot) / 6.0);
            return RED;
        }
    }

    /** Шкала наполняется от начала до fill, пустая часть прозрачная. Края светятся, на конце яркая точка. */
    private static void arc(Gfx g, float cx, float cy, float r, float stroke, double fill, Colors c) {
        if (fill <= 0.002) return;
        double fullSegs = fill * SEGS;
        float step = SWEEP / SEGS;
        for (int pass = 0; pass < 2; pass++) {          // сначала мягкое свечение, потом сама шкала
            for (int i = 0; i < SEGS && i < fullSegs; i++) {
                double frac = Math.min(1.0, fullSegs - i);
                float sweep = (float) (step * frac) + (frac >= 1.0 ? 0.7f : 0f);
                int col = c.at((i + 0.5) / SEGS);
                if (pass == 0) g.strokeArc(cx, cy, r, START + i * step, sweep, stroke * 1.9f, (0x30 << 24) | (col & 0xFFFFFF));
                else g.strokeArc(cx, cy, r, START + i * step, sweep, stroke, col);
            }
        }
        double ang = Math.toRadians(START + fill * SWEEP);
        float hx = cx + (float) Math.cos(ang) * r, hy = cy + (float) Math.sin(ang) * r;
        g.fillCircle(hx, hy, stroke * 0.95f, (0x55 << 24) | (c.at(fill) & 0xFFFFFF));
        g.fillCircle(hx, hy, stroke * 0.55f, 0xFFFFFFFF);
    }

    // --- электронные цифры -------------------------------------------------------------------

    // сегменты: 0 a верх, 1 b верх-право, 2 c низ-право, 3 d низ, 4 e низ-лево, 5 f верх-лево, 6 g середина
    private static final int[] DIGITS = {
            0b0111111, // 0: a b c d e f
            0b0000110, // 1: b c
            0b1011011, // 2: a b d e g
            0b1001111, // 3: a b c d g
            0b1100110, // 4: b c f g
            0b1101101, // 5: a c d f g
            0b1111101, // 6: a c d e f g
            0b0000111, // 7: a b c
            0b1111111, // 8
            0b1101111, // 9: a b c d f g
    };

    /** Рисует число электронным шрифтом по центру (cx, cy). */
    static void sevenSeg(Gfx g, String text, float cx, float cy, float h, float w, float t, int argb, boolean glow) {
        int n = text.length();
        float gap = 0.30f * w;
        float total = n * w + (n - 1) * gap;
        float x0 = cx - total / 2f;
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            int mask = ch == '-' ? 0b1000000 : (ch >= '0' && ch <= '9' ? DIGITS[ch - '0'] : 0);
            digit(g, mask, x0 + i * (w + gap), cy - h / 2f, w, h, t, argb, glow);
        }
    }

    private static void digit(Gfx g, int mask, float x, float y, float w, float h, float t, int argb, boolean glow) {
        float skew = 0.10f;           // лёгкий наклон, как на приборных ЖК
        float gp = t * 0.14f;         // щель между сегментами
        float xl = x + t / 2f, xr = x + w - t / 2f;
        float yt = y + t / 2f, yb = y + h - t / 2f, ym = y + h / 2f;
        for (int sgm = 0; sgm < 7; sgm++) {
            if ((mask & (1 << sgm)) == 0) continue;
            float[] p;
            switch (sgm) {
                case 0: p = hbar(xl, xr, yt, t, gp); break;
                case 1: p = vbar(xr, yt, ym, t, gp); break;
                case 2: p = vbar(xr, ym, yb, t, gp); break;
                case 3: p = hbar(xl, xr, yb, t, gp); break;
                case 4: p = vbar(xl, ym, yb, t, gp); break;
                case 5: p = vbar(xl, yt, ym, t, gp); break;
                default: p = hbar(xl, xr, ym, t, gp); break;
            }
            // наклон: сдвиг по x пропорционален высоте над нижней линией
            float yBase = y + h;
            for (int k = 0; k < p.length; k += 2) p[k] += (yBase - p[k + 1]) * skew;
            if (glow) g.fillPoly(grow(p, 1.28f), (0x30 << 24) | (argb & 0xFFFFFF));
            g.fillPoly(p, argb);
        }
    }

    /** Увеличивает многоугольник вокруг его центра: для мягкого свечения сегмента. */
    private static float[] grow(float[] p, float k) {
        float mx = 0, my = 0;
        int n = p.length / 2;
        for (int i = 0; i < p.length; i += 2) { mx += p[i]; my += p[i + 1]; }
        mx /= n; my /= n;
        float[] o = new float[p.length];
        for (int i = 0; i < p.length; i += 2) { o[i] = mx + (p[i] - mx) * k; o[i + 1] = my + (p[i + 1] - my) * k; }
        return o;
    }

    private static float[] hbar(float x0, float x1, float y, float t, float gp) {
        float a = x0 + gp, b = x1 - gp, hh = t / 2f;
        return new float[]{a, y, a + hh, y - hh, b - hh, y - hh, b, y, b - hh, y + hh, a + hh, y + hh};
    }

    private static float[] vbar(float x, float y0, float y1, float t, float gp) {
        float a = y0 + gp, b = y1 - gp, hh = t / 2f;
        return new float[]{x, a, x + hh, a + hh, x + hh, b - hh, x, b, x - hh, b - hh, x - hh, a + hh};
    }

    // --- утилиты -----------------------------------------------------------------------------

    static double clamp01(double v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    static int mix(int a, int b, double f) {
        f = clamp01(f);
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int r = (int) Math.round(ar + (br - ar) * f), gg = (int) Math.round(ag + (bg - ag) * f), bl = (int) Math.round(ab + (bb - ab) * f);
        return 0xFF000000 | (r << 16) | (gg << 8) | bl;
    }
}

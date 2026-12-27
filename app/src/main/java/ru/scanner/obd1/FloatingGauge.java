package ru.scanner.obd1;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

/**
 * Мини-табло поверх других приложений (как скорость в Waze): обороты, скорость, температура ОЖ.
 * Показывается, только пока приложение свёрнуто. Перетаскивается пальцем, касание открывает приложение,
 * долгое нажатие убирает табло. Все вызовы нужно делать из главного потока, кроме {@link #push}.
 */
public final class FloatingGauge {
    private static final String PREFS = "overlay";
    private static final int[] SIZES_DP = {96, 124, 160};

    private final Context ctx;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final GaugeRenderer renderer = new GaugeRenderer();
    private final GaugeRenderer.State target = new GaugeRenderer.State();
    private final GaugeRenderer.State shown = new GaugeRenderer.State();
    private GaugeView view;
    private WindowManager.LayoutParams lp;
    private Runnable onHiddenByUser;
    private volatile boolean fresh;

    public FloatingGauge(Context appCtx) {
        ctx = appCtx;
        wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static boolean canDraw(Context c) {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
    }

    /** Открывает системный экран, где нужно разрешить «Поверх других приложений». */
    public static void askPermission(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (RuntimeException ignored) {
        }
    }

    public void setOnHiddenByUser(Runnable r) {
        onHiddenByUser = r;
    }

    public boolean isShown() {
        return view != null;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public int sizeIndex() {
        int s = prefs().getInt("size", 1);
        return s < 0 ? 0 : Math.min(s, SIZES_DP.length - 1);
    }

    public void setSize(int idx) {
        prefs().edit().putInt("size", idx < 0 ? 0 : Math.min(idx, SIZES_DP.length - 1)).apply();
        if (view != null) {
            hide();
            show();
        }
    }

    public void setThresholds(double hot, double danger) {
        renderer.thHot = hot;
        renderer.thDanger = danger;
    }

    /** Свежие значения. Можно вызывать из любого потока. */
    public void push(boolean alive, double rpm, double speed, double ectC, boolean ectOk, boolean fahr) {
        target.alive = alive;
        target.rpm = rpm;
        target.speed = speed;
        target.ectC = ectC;
        target.ectOk = ectOk;
        target.fahr = fahr;
        if (view != null && !fresh) {
            fresh = true;
            ui.post(new Runnable() {
                @Override public void run() {
                    fresh = false;
                    if (view != null) view.invalidate();
                }
            });
        }
    }

    public void show() {
        if (view != null || !canDraw(ctx)) return;
        try {
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            view = new GaugeView(ctx, Math.round(SIZES_DP[sizeIndex()] * dm.density));
            int type = Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;
            lp = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = prefs().getInt("x", Math.round(12 * dm.density));
            lp.y = prefs().getInt("y", Math.round(120 * dm.density));
            clamp();
            wm.addView(view, lp);
        } catch (RuntimeException e) {
            view = null;
        }
    }

    public void hide() {
        if (view == null) return;
        try {
            wm.removeView(view);
        } catch (RuntimeException ignored) {
        }
        view = null;
    }

    /** Держит табло на экране после поворота телефона. */
    private void clamp() {
        if (lp == null || view == null) return;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int maxX = Math.max(0, dm.widthPixels - view.w), maxY = Math.max(0, dm.heightPixels - view.h);
        lp.x = Math.min(Math.max(0, lp.x), maxX);
        lp.y = Math.min(Math.max(0, lp.y), maxY);
    }

    private void openApp() {
        try {
            Intent open = new Intent(ctx, MainActivity.class);
            open.setAction(Intent.ACTION_MAIN);
            open.addCategory(Intent.CATEGORY_LAUNCHER);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(open);
        } catch (RuntimeException ignored) {
        }
    }

    /** Окно с рисунком и перетаскиванием. */
    private final class GaugeView extends View implements GaugeRenderer.Gfx {
        final int w, h;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private float downX, downY;
        private int startX, startY;
        private boolean dragging, longDone;
        private final Runnable longPress = new Runnable() {
            @Override public void run() {
                longDone = true;
                hide();
                if (onHiddenByUser != null) onHiddenByUser.run();
            }
        };

        GaugeView(Context c, int height) {
            super(c);
            h = height;
            w = Math.round(height * GaugeRenderer.ASPECT);
            shown.alive = false;
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(w, h);
        }

        @Override protected void onDraw(Canvas canvas) {
            // плавное наполнение шкал: значения догоняют цель
            boolean moving = false;
            shown.alive = target.alive;
            shown.ectOk = target.ectOk;
            shown.fahr = target.fahr;
            shown.speed = target.speed;
            double a = target.rpm - shown.rpm;
            if (Math.abs(a) > 8) { shown.rpm += a * 0.22; moving = true; } else shown.rpm = target.rpm;
            double b = target.ectC - shown.ectC;
            if (Math.abs(b) > 0.2) { shown.ectC += b * 0.15; moving = true; } else shown.ectC = target.ectC;
            if (!target.alive) { shown.rpm = 0; }
            cv = canvas;
            renderer.draw(this, w, h, shown);
            cv = null;
            if (moving) postInvalidateOnAnimation();
        }

        private Canvas cv;

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    longDone = false;
                    ui.postDelayed(longPress, 1100);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!dragging && Math.hypot(dx, dy) > 12 * getResources().getDisplayMetrics().density) {
                        dragging = true;
                        ui.removeCallbacks(longPress);
                    }
                    if (dragging) {
                        lp.x = startX + Math.round(dx);
                        lp.y = startY + Math.round(dy);
                        clamp();
                        try { wm.updateViewLayout(this, lp); } catch (RuntimeException ignored) { }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    ui.removeCallbacks(longPress);
                    if (dragging) prefs().edit().putInt("x", lp.x).putInt("y", lp.y).apply();
                    else if (!longDone) openApp();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    ui.removeCallbacks(longPress);
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }

        // --- Gfx ---
        @Override public void fillCircle(float cx, float cy, float r, int argb) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(argb);
            cv.drawCircle(cx, cy, r, p);
        }

        @Override public void strokeCircle(float cx, float cy, float r, float stroke, int argb) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(stroke);
            p.setColor(argb);
            cv.drawCircle(cx, cy, r, p);
        }

        @Override public void strokeArc(float cx, float cy, float r, float start, float sweep, float stroke, int argb) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(stroke);
            p.setStrokeCap(Paint.Cap.BUTT);
            p.setColor(argb);
            rect.set(cx - r, cy - r, cx + r, cy + r);
            cv.drawArc(rect, start, sweep, false, p);
        }

        @Override public void fillPoly(float[] xy, int argb) {
            path.reset();
            path.moveTo(xy[0], xy[1]);
            for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(argb);
            cv.drawPath(path, p);
        }

        @Override public void text(String s, float cx, float baseline, float size, int argb, boolean bold) {
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(size);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            p.setColor(argb);
            cv.drawText(s, cx, baseline, p);
        }
    }
}

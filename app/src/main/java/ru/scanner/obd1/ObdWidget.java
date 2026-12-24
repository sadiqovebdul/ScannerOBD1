package ru.scanner.obd1;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Виджет рабочего стола: температура, обороты, скорость и расход. Обновляется из опроса адаптера. */
public class ObdWidget extends AppWidgetProvider {
    private static final String PREFS = "widget";
    private static final int WHITE = 0xFFECE8DE, AMBER = 0xFFF2B134, RED = 0xFFF2574C, DIM = 0xFF8C93A0, OK = 0xFF47C981;

    @Override
    public void onUpdate(Context ctx, AppWidgetManager m, int[] ids) {
        draw(ctx, m, ids);
    }

    /**
     * Запоминает последнее состояние и перерисовывает виджеты, если они есть на рабочем столе.
     * state: 1 данные идут, 2 связь потеряна (были данные), 0 ещё не подключались.
     */
    public static void publish(Context ctx, String ect, String rpm, String spd, String cons, int lv, int state, long ts, String last) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(ctx);
            int[] ids = m.getAppWidgetIds(new ComponentName(ctx, ObdWidget.class));
            if (ids == null || ids.length == 0) return;
            SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
            e.putString("ect", ect).putString("rpm", rpm).putString("spd", spd).putString("cons", cons)
                    .putInt("lv", lv).putInt("state", state).putLong("ts", ts).putString("last", last == null ? "" : last);
            e.apply();
            draw(ctx, m, ids);
        } catch (RuntimeException ignored) {
            // виджет не должен ронять приложение
        }
    }

    /** Приложение остановило опрос: виджет больше не должен выглядеть живым. */
    public static void markStale(Context ctx) {
        try {
            SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (p.getInt("state", 0) != 1) return;
            p.edit().putInt("state", 2).apply();
            AppWidgetManager m = AppWidgetManager.getInstance(ctx);
            draw(ctx, m, m.getAppWidgetIds(new ComponentName(ctx, ObdWidget.class)));
        } catch (RuntimeException ignored) {
        }
    }

    private static void draw(Context ctx, AppWidgetManager m, int[] ids) {
        if (ids == null || ids.length == 0) return;
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int state = p.getInt("state", 0), lv = p.getInt("lv", 0);
        long ts = p.getLong("ts", 0);
        String last = p.getString("last", "");
        if (state == 1 && ts > 0 && System.currentTimeMillis() - ts > 20000) state = 2;   // приложение закрыто: данные устарели
        boolean live = state == 1;
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_obd);
        v.setTextViewText(R.id.w_ect, live ? p.getString("ect", "--") : "--");
        v.setTextViewText(R.id.w_rpm, live ? p.getString("rpm", "--") : "--");
        v.setTextViewText(R.id.w_spd, live ? p.getString("spd", "--") : "--");
        v.setTextViewText(R.id.w_cons, live ? p.getString("cons", "--") : "--");
        int c = !live ? DIM : lv >= 2 ? RED : lv == 1 ? AMBER : WHITE;
        v.setTextColor(R.id.w_ect, c);
        String time = ts > 0 ? new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(ts)) : "";
        String status;
        if (live) status = "Данные идут · " + time;
        else if (state == 2) status = "Связь потеряна" + (time.isEmpty() ? "" : " · данные от " + time.substring(0, 5));
        else status = "Открой приложение, чтобы подключиться";
        if (!live && !last.isEmpty()) status += " · последняя поездка " + last;
        v.setTextViewText(R.id.w_status, status);
        v.setTextColor(R.id.w_status, live ? OK : DIM);
        Intent open = new Intent(ctx, MainActivity.class);
        // как запуск с рабочего стола: уже открытое приложение просто выходит на передний план
        open.setAction(Intent.ACTION_MAIN);
        open.addCategory(Intent.CATEGORY_LAUNCHER);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.w_root, pi);
        m.updateAppWidget(ids, v);
    }
}

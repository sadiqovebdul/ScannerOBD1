package ru.scanner.obd1;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Голос на базе системного синтезатора речи; говорит поверх музыки (приглушает её) как навигатор. */
public final class Voice implements AlertEngine.Speaker {
    private final Context ctx;
    private final AudioManager am;
    private TextToSpeech tts;
    private volatile boolean ready;
    private String pending;
    private long pendingAt;
    private int seq;
    private AudioFocusRequest focus;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Фразы, которые ещё говорятся или стоят в очереди. Пока список не пуст, музыка остаётся приглушённой. */
    private final Set<String> live = new HashSet<String>();
    private boolean held;
    private volatile float volume = 1f;

    /** Сколько ждать после последней фразы, прежде чем вернуть громкость музыке (чтобы она не дёргалась между фразами). */
    private static final long RELEASE_DELAY_MS = 450;
    /** Пауза между «приглушить музыку» и началом речи: плеер успевает плавно убавить звук, а не «рубит» его вместе с голосом. */
    private static final long LEAD_IN_MS = 280;

    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                // фокус забрали (звонок и т.п.): замолкаем
                ui.post(new Runnable() { @Override public void run() { stopAll(); } });
            }
        }
    };

    public Voice(Context c) {
        ctx = c.getApplicationContext();
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        tts = new TextToSpeech(ctx, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS) return;
                try {
                    int r = tts.setLanguage(new Locale("ru", "RU"));
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) return;
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String id) { }
                        @Override public void onDone(String id) { finished(id); }
                        @Override public void onError(String id) { finished(id); }
                        @Override public void onStop(String id, boolean interrupted) { finished(id); }
                    });
                    ready = true;
                    String p = pending;
                    pending = null;
                    if (p != null && System.currentTimeMillis() - pendingAt < 10000) say(p, false);
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    /** Громкость голоса относительно громкости мультимедиа на телефоне, 0.1..1. */
    public void setVolume(float v) {
        volume = v < 0.1f ? 0.1f : (v > 1f ? 1f : v);
    }

    public boolean isReady() {
        return ready;
    }

    @Override
    public void say(final String text, final boolean urgent) {
        if (!ready) {
            pending = text;
            pendingAt = System.currentTimeMillis();
            return;
        }
        final String id = "v" + (++seq);
        synchronized (live) {
            if (urgent) live.clear();
            live.add(id);
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (tts == null) return;
                ui.removeCallbacks(releaseTask);
                boolean first = !held;
                grab();
                Runnable speak = new Runnable() {
                    @Override public void run() {
                        try {
                            if (tts == null) return;
                            Bundle params = new Bundle();
                            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
                            int r = tts.speak(text, urgent ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, params, id);
                            if (r != TextToSpeech.SUCCESS) finished(id);
                        } catch (RuntimeException e) {
                            finished(id);
                        }
                    }
                };
                if (first) ui.postDelayed(speak, LEAD_IN_MS); else ui.post(speak);
            }
        });
    }

    private void finished(String id) {
        boolean empty;
        synchronized (live) {
            live.remove(id);
            empty = live.isEmpty();
        }
        if (empty) {
            ui.removeCallbacks(releaseTask);
            ui.postDelayed(releaseTask, RELEASE_DELAY_MS);
        }
    }

    private final Runnable releaseTask = new Runnable() {
        @Override public void run() {
            synchronized (live) {
                if (!live.isEmpty()) return;
            }
            release();
        }
    };

    private void stopAll() {
        synchronized (live) { live.clear(); }
        try { if (tts != null) tts.stop(); } catch (RuntimeException ignored) { }
        release();
    }

    private void grab() {
        if (held) return;
        try {
            int r;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focus == null) {
                    focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setOnAudioFocusChangeListener(focusListener, ui).build();
                }
                r = am.requestAudioFocus(focus);
            } else {
                r = am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
            if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) held = true;
        } catch (RuntimeException ignored) {
        }
    }

    /** Возвращает музыке громкость. Вызывается только когда все фразы договорены. */
    private void release() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focus != null) am.abandonAudioFocusRequest(focus);
            } else {
                am.abandonAudioFocus(focusListener);
            }
        } catch (RuntimeException ignored) {
        }
        held = false;
    }

    public void shutdown() {
        ready = false;
        ui.removeCallbacksAndMessages(null);
        synchronized (live) { live.clear(); }
        release();
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (RuntimeException ignored) {
        }
        tts = null;
    }
}

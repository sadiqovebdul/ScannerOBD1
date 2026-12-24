package ru.scanner.obd1;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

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
                        @Override public void onDone(String id) { release(); }
                        @Override public void onError(String id) { release(); }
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

    public boolean isReady() {
        return ready;
    }

    @Override
    public void say(String text, boolean urgent) {
        if (!ready) {
            pending = text;
            pendingAt = System.currentTimeMillis();
            return;
        }
        try {
            grab();
            tts.speak(text, urgent ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, null, "v" + (++seq));
        } catch (RuntimeException ignored) {
        }
    }

    private void grab() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focus == null) {
                    focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build();
                }
                am.requestAudioFocus(focus);
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void release() {
        try {
            if (tts != null && tts.isSpeaking()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focus != null) am.abandonAudioFocusRequest(focus);
            } else {
                am.abandonAudioFocus(null);
            }
        } catch (RuntimeException ignored) {
        }
    }

    public void shutdown() {
        ready = false;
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

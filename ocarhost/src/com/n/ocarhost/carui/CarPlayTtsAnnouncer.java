package com.n.ocarhost.carui;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

/**
 * Thread-safe Android TextToSpeech wrapper for CarPlay message announcements.
 * Requests transient audio focus with ducking so music lowers smoothly while
 * reading notifications aloud. Every platform call is guarded against devices
 * without a usable TTS engine.
 */
public final class CarPlayTtsAnnouncer {
    private final Context appContext;
    private final Object lock = new Object();

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean initFailed = false;
    private String pendingText = null;
    private boolean speaking = false;

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus = false;

    private final AudioManager.OnAudioFocusChangeListener legacyFocusListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    // Ducking granted transiently; nothing to restore.
                }
            };

    public CarPlayTtsAnnouncer(Context context) {
        Context app = null;
        try {
            app = context.getApplicationContext();
        } catch (Throwable ignored) {
        }
        appContext = app != null ? app : context;
    }

    /** Speaks the given text, initialising the TTS engine lazily on first use. */
    public void speak(String text) {
        if (text == null) return;
        final String trimmed = text.trim();
        if (trimmed.length() == 0) return;

        String toSpeak = null;
        synchronized (lock) {
            if (tts == null && !initFailed) {
                pendingText = trimmed;
                try {
                    tts = new TextToSpeech(appContext, new TextToSpeech.OnInitListener() {
                        @Override
                        public void onInit(int status) {
                            handleInit(status);
                        }
                    });
                } catch (Throwable t) {
                    initFailed = true;
                    tts = null;
                    pendingText = null;
                }
                return;
            }
            if (!ttsReady || tts == null) {
                if (!initFailed) pendingText = trimmed;
                return;
            }
            toSpeak = trimmed;
        }
        speakNow(toSpeak);
    }

    private void handleInit(int status) {
        String toSpeak = null;
        synchronized (lock) {
            if (status != TextToSpeech.SUCCESS || tts == null) {
                initFailed = true;
                pendingText = null;
                return;
            }
            try {
                int res = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                if (res == TextToSpeech.LANG_MISSING_DATA
                        || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    res = tts.setLanguage(Locale.CHINESE);
                    if (res == TextToSpeech.LANG_MISSING_DATA
                            || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.getDefault());
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
            } catch (Throwable ignored) {
            }
            try {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        synchronized (lock) {
                            speaking = true;
                        }
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        finishSpeaking();
                    }

                    @Override
                    public void onError(String utteranceId) {
                        finishSpeaking();
                    }

                    @Override
                    public void onStop(String utteranceId, boolean interrupted) {
                        finishSpeaking();
                    }
                });
            } catch (Throwable ignored) {
            }
            ttsReady = true;
            toSpeak = pendingText;
            pendingText = null;
        }
        if (toSpeak != null) speakNow(toSpeak);
    }

    private void speakNow(String text) {
        if (text == null || text.length() == 0) return;
        synchronized (lock) {
            if (!ttsReady || tts == null) return;
            speaking = true;
        }
        requestFocus();
        try {
            int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null,
                    "carplay_tts_" + SystemClock.uptimeMillis());
            if (result != TextToSpeech.SUCCESS) {
                finishSpeaking();
            }
        } catch (Throwable t) {
            finishSpeaking();
        }
    }

    private void finishSpeaking() {
        synchronized (lock) {
            speaking = false;
        }
        abandonFocus();
    }

    private void requestFocus() {
        synchronized (lock) {
            try {
                if (audioManager == null) {
                    audioManager = (AudioManager) appContext.getSystemService(
                            Context.AUDIO_SERVICE);
                }
                if (audioManager == null) return;
                if (Build.VERSION.SDK_INT >= 26) {
                    if (focusRequest == null) {
                        AudioAttributes attrs = new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build();
                        focusRequest = new AudioFocusRequest.Builder(
                                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                                .setAudioAttributes(attrs)
                                .setOnAudioFocusChangeListener(
                                        new AudioManager.OnAudioFocusChangeListener() {
                                            @Override
                                            public void onAudioFocusChange(int focusChange) {
                                            }
                                        })
                                .build();
                    }
                    audioManager.requestAudioFocus(focusRequest);
                } else {
                    audioManager.requestAudioFocus(legacyFocusListener,
                            AudioManager.STREAM_MUSIC,
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                }
                hasAudioFocus = true;
            } catch (Throwable ignored) {
            }
        }
    }

    private void abandonFocus() {
        synchronized (lock) {
            try {
                if (audioManager != null && hasAudioFocus) {
                    if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                        audioManager.abandonAudioFocusRequest(focusRequest);
                    } else {
                        audioManager.abandonAudioFocus(legacyFocusListener);
                    }
                }
            } catch (Throwable ignored) {
            }
            hasAudioFocus = false;
        }
    }

    /** Stops any in-flight utterance and releases audio focus. */
    public void stop() {
        synchronized (lock) {
            pendingText = null;
            if (tts != null && ttsReady) {
                try {
                    tts.stop();
                } catch (Throwable ignored) {
                }
            }
            speaking = false;
        }
        abandonFocus();
    }

    public boolean isSpeaking() {
        synchronized (lock) {
            return speaking;
        }
    }

    public void release() {
        stop();
        synchronized (lock) {
            if (tts != null) {
                try {
                    tts.shutdown();
                } catch (Throwable ignored) {
                }
            }
            tts = null;
            ttsReady = false;
            initFailed = false;
            pendingText = null;
            focusRequest = null;
            audioManager = null;
        }
    }
}

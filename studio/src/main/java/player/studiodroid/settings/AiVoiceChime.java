package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognizerIntent;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Keeps Android's speech recognition from chiming each time it starts and stops listening, which in a conversation is
 * every few seconds. It has no setting for that. From Android 13 on the app opens the microphone and hands over the
 * sound, so the recognizer has nothing to announce; its older
 * versions may do that too, and where not, the chime's volume is off while it listens. Main thread only.
 */
final class AiVoiceChime {
    private static final int RATE = 16000;
    /** What Google's recognizer chimes on. */
    private static final int STREAM = AudioManager.STREAM_NOTIFICATION;
    /** Whether this device's recognizer takes the sound: not known yet, yes, no. */
    private static final String MUTED = "voiceChimeMuted", TAKES = "voiceTakesSound";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Context context;
    private final AudioManager audio;
    private final Runnable unmute = this::unmute;
    private AudioRecord mic;
    private boolean handed;
    private ParcelFileDescriptor hears;

    AiVoiceChime(Context context) {
        this.context = context.getApplicationContext();
        audio = this.context.getSystemService(AudioManager.class);
        unmute();   // (the app was killed while it listened)
    }

    /** Before a round of listening. */
    void listening(Intent how) {
        close();
        handed = false;
        int takes = prefs().getInt(TAKES, Build.VERSION.SDK_INT >= 33 ? 1 : 0);
        if (takes < 1) mute();
        if (takes >= 0 && open()) {
            handed = true;
            how.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, hears)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE);
        } else {
            mute();
        }
    }

    /** The recognizer listens. True if to a microphone of its own instead of what it was handed: start again. */
    boolean ignored() {
        if (mic == null || prefs().getInt(TAKES, 0) == 1) return false;
        boolean own = false;
        for (AudioRecordingConfiguration c : audio.getActiveRecordingConfigurations())
            own |= c.getClientAudioSource() == MediaRecorder.AudioSource.VOICE_RECOGNITION && c.getClientAudioSessionId() != mic.getAudioSessionId();
        prefs().edit().putInt(TAKES, own ? -1 : 1).apply();
        return own;
    }

    /** The round is over. (The chime for that comes a moment later.) */
    void over() {
        close();
        MAIN.removeCallbacks(unmute);
        MAIN.postDelayed(unmute, 700);
    }

    /** Something is to be heard now. */
    void aloud() {
        MAIN.removeCallbacks(unmute);
        unmute();
    }

    /** The recognizer failed: true if that may be because of the sound it was handed, which it won't be again. */
    boolean refuse() {
        if (mic == null && !handed) return false;
        handed = false;
        prefs().edit().putInt(TAKES, -1).apply();
        return true;
    }

    // ---------------------------------------------------------------- the microphone, for the recognizer
    @SuppressLint("MissingPermission")   // (AiVoice.allowed, before a conversation begins)
    private boolean open() {
        try {
            int size = Math.max(RATE / 5 * 2, AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
            AudioRecord m = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size * 2);
            if (m.getState() != AudioRecord.STATE_INITIALIZED) {
                m.release();
                return false;
            }
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            mic = m;
            hears = pipe[0];
            m.startRecording();
            ParcelFileDescriptor out = pipe[1];
            new Thread(() -> pass(m, out), "voice-mic").start();
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w("StudioDroid", "microphone for speech recognition: " + e);
            close();
            return false;
        }
    }

    private static void pass(AudioRecord m, ParcelFileDescriptor pipe) {
        byte[] b = new byte[RATE / 25 * 2];   // 40 ms
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe)) {
            for (int n; (n = m.read(b, 0, b.length)) > 0; ) out.write(b, 0, n);
        } catch (IOException | RuntimeException e) {
            // (the recognizer has heard enough)
        } finally {
            m.release();
        }
    }

    /** The sound is handed over: the recognizer then goes on until that ends, however long nothing is said. */
    boolean handing() {
        return mic != null;
    }

    /** The user has finished speaking: the end of the sound, which is when the recognizer gives its result. */
    void enough() {
        if (mic != null) {
            try {
                mic.stop();   // (its thread ends with that, and lets go of it)
            } catch (IllegalStateException e) {
                // (already released by it)
            }
        }
        mic = null;
    }

    private void close() {
        enough();
        try {
            if (hears != null) hears.close();
        } catch (IOException e) {
            Log.w("StudioDroid", e);
        }
        hears = null;
    }

    // ---------------------------------------------------------------- the chime's volume
    private SharedPreferences prefs() {
        return AiChat.prefs(context);
    }

    private void mute() {
        MAIN.removeCallbacks(unmute);
        if (prefs().getBoolean(MUTED, false) || audio.isStreamMute(STREAM)) return;
        prefs().edit().putBoolean(MUTED, true).commit();   // (known even if the app is killed next)
        try {
            audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_MUTE, 0);
        } catch (SecurityException e) {   // (Do Not Disturb is on, or would be)
            prefs().edit().remove(MUTED).apply();
        }
    }

    private void unmute() {
        if (!prefs().getBoolean(MUTED, false)) return;
        try {
            audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_UNMUTE, 0);
            prefs().edit().remove(MUTED).apply();
        } catch (SecurityException e) {
            Log.w("StudioDroid", "chime: " + e);   // (tried again with the next conversation)
        }
    }
}

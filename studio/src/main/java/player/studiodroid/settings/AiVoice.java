package player.studiodroid.settings;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Records a voice message; one at a time. */
final class AiVoice {
    private static final int RATE = 16000, MAX_SECONDS = 120;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static AiVoice now;

    interface Done {
        /** Null: there was nothing in it, or it was cancelled. */
        void on(AiFiles.Attached recording);
    }

    private final Activity activity;
    private final Done done;
    private volatile boolean on = true, keep;

    private AiVoice(Activity activity, Done done) {
        this.activity = activity;
        this.done = done;
    }

    static boolean recording() {
        return now != null;
    }

    /** False: not allowed (yet); Android is asking, or its settings are open. */
    static boolean allowed(Activity activity) {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            boolean asked = AiChat.prefs(activity).getBoolean("micAsked", false);
            if (asked && !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                Toast.makeText(activity, "Allow the microphone for Void Studio here.", Toast.LENGTH_LONG).show();
                activity.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", activity.getPackageName(), null)));
            } else {
                AiChat.prefs(activity).edit().putBoolean("micAsked", true).apply();
                activity.requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 0);
            }
            return false;
        }
        return true;
    }

    /** False: it isn't recording. */
    @SuppressLint("MissingPermission")
    static boolean start(Activity activity, Done done) {
        if (now != null) return false;
        if (!allowed(activity)) return false;
        AudioRecord mic = null;
        try {
            int size = Math.max(RATE, AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
            mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size);
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("not recording");
        } catch (IllegalStateException | IllegalArgumentException e) {
            Log.w("StudioDroid", "microphone", e);
            if (mic != null) mic.release();
            Toast.makeText(activity, "The microphone isn't available.", Toast.LENGTH_LONG).show();
            return false;
        }
        AiVoice v = now = new AiVoice(activity, done);
        AudioRecord from = mic;
        new Thread(() -> v.record(from)).start();
        return true;
    }

    /** KEEP false: thrown away. */
    static void stop(boolean keep) {
        if (now == null) return;
        now.keep = keep;
        now.on = false;
    }

    private void record(AudioRecord mic) {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        byte[] buf = new byte[RATE / 5];
        while (on && pcm.size() < RATE * 2 * MAX_SECONDS) {
            int n = mic.read(buf, 0, buf.length);
            if (n <= 0) break;
            pcm.write(buf, 0, n);
        }
        if (on) keep = true;   // (as long as it gets)
        mic.stop();
        mic.release();
        AiFiles.Attached a = null;
        if (keep && pcm.size() > RATE) {   // (half a second)
            try {
                a = AiFiles.voice(activity, wav(pcm.toByteArray()), Math.max(1, pcm.size() / (RATE * 2)));
            } catch (IOException e) {
                Log.w("StudioDroid", "voice message", e);
            }
        }
        AiFiles.Attached got = a;
        MAIN.post(() -> {
            now = null;
            done.on(got);
        });
    }

    private static byte[] wav(byte[] pcm) {
        ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length).put(pcm);
        return b.array();
    }
}

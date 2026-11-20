package player.studiodroid.runtime;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * Studio's sound. Wine plays into a PulseAudio null sink in the rootfs (studio.sh start_audio); this reads
 * the sink's monitor as raw 48 kHz stereo s16le (studio.sh audio) and plays it through an AudioTrack for as
 * long as Studio runs.
 */
public final class StudioAudio {
    private static final String TAG = "StudioDroid";
    private static final int RATE = 48000, FRAME = 4;
    /** More queued than this (the reader fell behind the sink's clock) is dropped to keep up with the picture, down to
     * TARGET_BACKLOG in one go. Dropping only the 10 ms slice in hand each time the backlog was over the line kept it
     * hovering there (~550 ms behind with the track's buffer) and cut a lone slice out of every burst: clicks. */
    private static final int MAX_BACKLOG = RATE * FRAME / 4, TARGET_BACKLOG = RATE * FRAME / 25;   // 250 ms, 40 ms
    /** The track's buffer, and how much is written before it starts: the sound arrives through a PRoot pipe in
     * uneven bursts, and a short buffer (a low-latency "fast" track drains every few ms) ran dry between them
     * tens of thousands of times a session, which is what made it crunchy on the POCO F1. */
    private static final int BUFFER = RATE * FRAME / 5, PREFILL = RATE * FRAME / 16;   // 200 ms, 62 ms

    private static Thread player, installer;

    private StudioAudio() {
    }

    /** Plays Studio's sound until Studio exits; a no-op while it already does. */
    static synchronized void start(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!new File(Runtime.rootfs(app), "usr/bin/pacat").exists()) {
            install(app);   // sound from Studio's next start on
            return;
        }
        if (player != null && player.isAlive())
            return;
        player = new Thread(() -> play(app), "studio audio");
        player.start();
    }

    /** Installs added PulseAudio after setup ran without it (older installs). */
    public static synchronized void install(Context ctx) {
        Context app = ctx.getApplicationContext();
        File root = Runtime.rootfs(app);
        if (!new File(root, "opt/studio-droid/.ready").exists() || new File(root, "usr/bin/pacat").exists()
                || (installer != null && installer.isAlive()))
            return;
        installer = new Thread(() -> {
            try {
                Process p = Runtime.script(app, true, "setup.sh", "audio")
                        .redirectErrorStream(true).redirectOutput(Runtime.logFile(app, "audio-setup")).start();
                Log.i(TAG, "installing PulseAudio: exit " + p.waitFor());
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "cannot install PulseAudio", e);
            }
        }, "audio setup");
        installer.start();
    }

    private static void play(Context ctx) {
        // Audio priority: at the default one, a busy phone (Studio loading, FEX compiling) left the track to run dry.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        // Studio may still be starting when this is asked for; give it time to come up.
        for (int i = 0; i < 20 && !RuntimeService.studioRunning(); i++)
            sleep(500);
        while (RuntimeService.studioRunning()) {
            Process reader = null;
            AudioTrack track = null;
            try {
                // stdout is the PCM, nothing else: Runtime.script merges stderr into it, and one stray line (PRoot's
                // warnings, env.sh's 73-byte FEX note) shifted every sample by a byte, which played as loud crunchy
                // noise (POCO F1, 2026-11-14).
                reader = Runtime.script(ctx, false, "studio.sh", "audio").redirectErrorStream(false)
                        .redirectError(Runtime.logFile(ctx, "audio")).start();
                int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                        .setBufferSizeInBytes(Math.max(min * 2, BUFFER))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                long written = 0;
                boolean playing = false;
                InputStream in = reader.getInputStream();
                byte[] buf = new byte[RATE * FRAME / 100 + FRAME];   // 10 ms, and room to finish a split frame
                int n, rest = 0;
                while ((n = in.read(buf, rest, buf.length - rest)) > 0) {
                    int total = rest + n;
                    int whole = total - total % FRAME;
                    int backlog = in.available();
                    if (backlog > MAX_BACKLOG) {
                        // Behind: this read and the queue down to TARGET_BACKLOG go, at once. The trailing partial frame
                        // goes too, with the bytes that complete it, so what is left starts on a frame: a misaligned
                        // stream plays as loud noise.
                        long drop = backlog - TARGET_BACKLOG;
                        drop -= (total - whole + drop) % FRAME;
                        while (drop > 0) {
                            int got = in.read(buf, 0, (int) Math.min(buf.length, drop));
                            if (got < 0) throw new IOException("Studio audio ended");
                            drop -= got;
                        }
                        rest = 0;
                        continue;
                    }
                    for (int offset = 0; offset < whole;) {
                        int wrote = track.write(buf, offset, whole - offset);
                        if (wrote <= 0) throw new IOException("AudioTrack write failed: " + wrote);
                        offset += wrote;
                    }
                    written += whole;
                    if (!playing && written >= PREFILL) {
                        track.play();   // with some sound queued, so the first bursts' gaps don't starve it
                        playing = true;
                    }
                    rest = total - whole;
                    System.arraycopy(buf, whole, buf, 0, rest);
                }
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "Studio audio stopped", e);
            } finally {
                if (track != null) {
                    track.pause();
                    track.flush();
                    track.release();
                }
                if (reader != null)
                    reader.destroy();
            }
            sleep(2000);   // the PulseAudio server is (re)starting with Studio
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}

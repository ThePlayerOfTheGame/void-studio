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
    /** More queued than this (the reader fell behind the sink's clock) is dropped to keep up with the picture. */
    private static final int MAX_BACKLOG = RATE * FRAME / 8;   // 125 ms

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
        // Studio may still be starting when this is asked for; give it time to come up.
        for (int i = 0; i < 20 && !RuntimeService.studioRunning(); i++)
            sleep(500);
        while (RuntimeService.studioRunning()) {
            Process reader = null;
            AudioTrack track = null;
            try {
                reader = Runtime.script(ctx, false, "studio.sh", "audio")
                        .redirectError(Runtime.logFile(ctx, "audio")).start();
                int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                        .setBufferSizeInBytes(Math.max(min * 2, RATE * FRAME / 20))
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                track.play();
                InputStream in = reader.getInputStream();
                byte[] buf = new byte[RATE * FRAME / 100 + FRAME];   // 10 ms, and room to finish a split frame
                int n;
                while ((n = in.read(buf, 0, buf.length - FRAME)) > 0) {
                    int backlog = in.available();
                    if (backlog > MAX_BACKLOG) {
                        long skip = backlog - backlog % FRAME;
                        while (skip > 0) skip -= in.skip(skip);
                        continue;
                    }
                    // Keep whole frames: a split frame would swap the channels and turn the rest into noise.
                    int whole = n - n % FRAME;
                    if (whole < n) {
                        int rest = n - whole, got = 0;
                        while (got < FRAME - rest) {
                            int m = in.read(buf, n + got, FRAME - rest - got);
                            if (m <= 0) break;
                            got += m;
                        }
                        whole = n + got;
                    }
                    track.write(buf, 0, whole);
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

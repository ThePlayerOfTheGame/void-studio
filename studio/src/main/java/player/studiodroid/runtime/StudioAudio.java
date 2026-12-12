package player.studiodroid.runtime;

import player.studiodroid.overlay.MobileOverlay;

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
 *
 * Not while the app is off the screen: Studio is then held stopped most of the time (StudioIdle paces its
 * container), so the sink's clock went on streaming 192 KB/s of silence that the track played, running dry each
 * time a burst was late. The reader (parec) is ended then and started again when the app is back. And after
 * SILENCE_MS of nothing but silence the track is paused and flushed (Studio idles silent most of the time): the
 * PCM is still read, so the first sound after it starts the track again, prefilled as at the start.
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

    /** Silence this long pauses the track (samples within SILENT_LEVEL of 0 count as silence: dither). */
    private static final int SILENCE_MS = 1500, SILENCE_RELEASE_MS = 10000, SILENT_LEVEL = 4;

    private static Thread player, installer;
    /** The app is off the screen (StudioIdle "idle 2"): no reader, no track. */
    private static volatile boolean away;
    private static final Object awayLock = new Object();
    /** The running reader, ended from foreground(false) so the player's blocking read returns. */
    private static volatile Process reading;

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

    /**
     * The app came on (SHOWN) or went off the screen. Off it, the reader ends and the track is released; back on, a
     * new reader starts at once (a stream that starts afresh starts on a frame). Any thread.
     */
    public static void foreground(boolean shown) {
        synchronized (awayLock) {
            if (away == !shown) return;
            away = !shown;
            awayLock.notifyAll();
        }
        Process r = reading;
        if (!shown && r != null) r.destroy();
    }

    /** Whether the 10 ms of s16le samples in BUF[0, LEN) are all (near) silent. */
    static boolean silent(byte[] buf, int len) {
        for (int i = 0; i + 1 < len; i += 2) {
            int v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
            if (v > SILENT_LEVEL || v < -SILENT_LEVEL) return false;
        }
        return true;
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

    private static AudioTrack createTrack() {
        int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(Math.max(min * 2, BUFFER))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    }

    private static void play(Context ctx) {
        // Audio priority: at the default one, a busy phone (Studio loading, FEX compiling) left the track to run dry.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        // Studio may still be starting when this is asked for; give it time to come up.
        for (int i = 0; i < 20 && !RuntimeService.studioRunning(); i++)
            sleep(500);
        while (RuntimeService.studioRunning()) {
            synchronized (awayLock) {
                while (away && RuntimeService.studioRunning()) {
                    try {
                        awayLock.wait(2000);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            if (!RuntimeService.studioRunning()) break;
            boolean lowMem = Runtime.memorySaver(ctx);
            if ((Runtime.veryLowMemoryDevice(ctx) && MobileOverlay.isSigningIn())
                    || (lowMem && (MobileOverlay.isSigningIn() || (MobileOverlay.enabled && !MobileOverlay.uiReady)))) {
                sleep(2000);
                continue;
            }
            Process reader = null;
            AudioTrack track = null;
            try {
                // stdout is the PCM, nothing else: Runtime.script merges stderr into it, and one stray line (PRoot's
                // warnings, env.sh's 73-byte FEX note) shifted every sample by a byte, which played as loud crunchy
                // noise (POCO F1, 2026-11-14).
                reader = Runtime.script(ctx, false, "studio.sh", "audio").redirectErrorStream(false)
                        .redirectError(Runtime.logFile(ctx, "audio")).start();
                reading = reader;
                if (away) throw new IOException("the app went off the screen");
                // On SD_LOW_MEMORY=2 (memorySaver), defer AudioTrack allocation until non-silent audio arrives
                // and run at background priority while silent so idle edit mode doesn't hold AudioFlinger open.
                boolean highPrio = !lowMem;
                if (lowMem) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } else {
                    track = createTrack();
                }
                long written = 0, quiet = 0;
                boolean playing = false;
                final long silenceBytes = (long) RATE * FRAME * SILENCE_MS / 1000;
                final long releaseBytes = (long) RATE * FRAME * SILENCE_RELEASE_MS / 1000;
                InputStream in = reader.getInputStream();
                // Larger 50 ms read chunks on memorySaver cut Java/PRoot pipe wakeups by 5x.
                byte[] buf = new byte[RATE * FRAME / (lowMem ? 20 : 100) + FRAME];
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
                    // A long silence: the track is paused and emptied, the PCM still read (and dropped) until sound
                    // comes again, which is written and played as at the start (after PREFILL).
                    boolean isSilent = silent(buf, whole);
                    quiet = isSilent ? quiet + whole : 0;
                    if (lowMem && track == null && isSilent) {
                        rest = total - whole;
                        System.arraycopy(buf, whole, buf, 0, rest);
                        continue;
                    }
                    if (quiet >= silenceBytes) {
                        if (playing && track != null) {
                            track.pause();
                            track.flush();
                            playing = false;
                            written = 0;
                        }
                        if (lowMem && track != null && quiet >= releaseBytes) {
                            track.release();
                            track = null;
                        }
                        if (lowMem && highPrio) {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                            highPrio = false;
                        }
                        rest = total - whole;
                        System.arraycopy(buf, whole, buf, 0, rest);
                        continue;
                    }
                    if (!highPrio) {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                        highPrio = true;
                    }
                    if (track == null) track = createTrack();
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
                if (away) Log.i(TAG, "Studio audio paused (the app is off the screen)");
                else Log.e(TAG, "Studio audio stopped", e);
            } finally {
                reading = null;
                if (track != null) {
                    track.pause();
                    track.flush();
                    track.release();
                }
                if (reader != null)
                    reader.destroy();
            }
            if (!away) sleep(2000);   // the PulseAudio server is (re)starting with Studio
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}

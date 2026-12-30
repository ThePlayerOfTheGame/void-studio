package player.studiodroid.overlay;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Viewport-only screenshot and MP4 screen recording for Void Studio.
 * Captures strictly LorieView's 3D viewport rectangle via PixelCopy (no Android chrome,
 * no MediaProjection prompt); the Record button itself shows the time and stops it.
 */
public final class ViewportCapture {
    private static final String TAG = "StudioDroid";
    private static final String FOLDER = "Void Studio";
    private static final int FPS = 24;
    private static final int FRAME_MS = 1000 / FPS;
    /** After the device turns, or the viewport moves, Studio takes a moment to fit its picture to the new area, and
     *  until then what is on screen is stretched or shows its panels: the video keeps its last frame that long. */
    private static final int TURN_HOLD_MS = 1500, MOVE_HOLD_MS = 400;
    private static final int MAX_DIM = 1280;
    private static final int BITRATE = 6_000_000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private static final Paint SMOOTH = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final AtomicBoolean recording = new AtomicBoolean(false);
    private static final AtomicBoolean copyInFlight = new AtomicBoolean(false);

    private static HandlerThread copyThread;
    private static Handler copyHandler;
    private static MediaCodec encoder;
    private static Surface inputSurface;
    private static MediaMuxer muxer;
    private static int videoTrack = -1;
    private static boolean muxerStarted;
    private static File tempVideo;
    private static Bitmap frameBuffer;
    private static int encW, encH;
    private static long recordStartMs;
    private static Rect lastRect;          // the capture thread's: where the viewport was, the view's size,
    private static int lastViewW, lastViewH;
    private static long holdUntil;         // and until when frames are left out (settled)
    private static Context recordingApp;   // to save with, whatever has become of the activity
    private static RecordingBorder border;
    private static Runnable onTick;
    private static Runnable onStateChanged;

    private ViewportCapture() {}

    static boolean isRecording() {
        return recording.get();
    }

    /** CHANGED: recording began or ended. TICK: each second of it, for the time on the Record button. */
    static void setCallbacks(Runnable changed, Runnable tick) {
        onStateChanged = changed;
        onTick = tick;
    }

    /** "0:07", the time recorded so far. */
    static String elapsed() {
        long sec = Math.max(0, (SystemClock.elapsedRealtime() - recordStartMs) / 1000);
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    /** The part of the 3D view that can be seen, inside LorieView (any thread). */
    static Rect viewportRect(LorieView view) {
        if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) return null;
        Rect r = view.getInputViewport();
        if (r == null || r.isEmpty()) r = view.getAvailableRect();
        if (r == null || r.isEmpty()) r = new Rect(0, 0, view.getWidth(), view.getHeight());
        Rect out = new Rect(r);
        if (!out.intersect(0, 0, view.getWidth(), view.getHeight())) return null;
        // The document tabs lie over the picture's top: what is under them isn't seen, nor saved, and the red line round
        // a recording had its top edge there.
        out.top = Math.max(out.top, MobileOverlay.belowStrip(view, out.top));
        if (out.width() < 16 || out.height() < 16) return null;
        return out;
    }

    /** Captures a PNG screenshot of the 3D viewport and saves it to Pictures/Void Studio. */
    static void screenshot(MainActivity activity) {
        if (activity == null || activity.isDestroyed()) return;
        LorieView view = activity.getLorieView();
        Rect rect = viewportRect(view);
        if (rect == null || !view.isShown() || !view.getHolder().getSurface().isValid()) {
            Toast.makeText(activity, "Viewport is not ready to capture", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Bitmap bmp = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(view, rect, bmp, result -> {
                if (result != PixelCopy.SUCCESS) {
                    bmp.recycle();
                    Toast.makeText(activity, "Couldn't capture screenshot", Toast.LENGTH_SHORT).show();
                    return;
                }
                flashShutter(activity, view, rect);
                Context app = activity.getApplicationContext();
                IO.execute(() -> {
                    String saved = savePng(app, bmp);
                    bmp.recycle();
                    MAIN.post(() -> Toast.makeText(app,
                            saved != null ? "Screenshot saved: " + saved : "Couldn't save screenshot",
                            Toast.LENGTH_SHORT).show());
                });
            }, MAIN);
        } catch (IllegalArgumentException | OutOfMemoryError e) {
            Log.w(TAG, "viewport screenshot failed", e);
            Toast.makeText(activity, "Couldn't capture screenshot", Toast.LENGTH_SHORT).show();
        }
    }

    /** Starts or stops MP4 recording of the 3D viewport. */
    static void toggleRecording(MainActivity activity) {
        if (recording.get()) {
            stopRecording(activity, true);
        } else {
            startRecording(activity);
        }
    }

    static void startRecording(MainActivity activity) {
        if (activity == null || activity.isDestroyed() || recording.get()) return;
        LorieView view = activity.getLorieView();
        Rect rect = viewportRect(view);
        if (rect == null || !view.isShown() || !view.getHolder().getSurface().isValid()) {
            Toast.makeText(activity, "Viewport is not ready to record", Toast.LENGTH_SHORT).show();
            return;
        }

        int[] dims = alignedSize(rect.width(), rect.height(), MAX_DIM);
        encW = dims[0];
        encH = dims[1];

        try {
            File cache = new File(activity.getCacheDir(), "recordings");
            //noinspection ResultOfMethodCallIgnored
            cache.mkdirs();
            tempVideo = new File(cache, "rec-" + System.currentTimeMillis() + ".mp4");

            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = encoder.createInputSurface();
            encoder.start();

            muxer = new MediaMuxer(tempVideo.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            videoTrack = -1;
            muxerStarted = false;

            copyThread = new HandlerThread("viewport-capture");
            copyThread.start();
            copyHandler = new Handler(copyThread.getLooper());
            frameBuffer = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);

            recording.set(true);
            copyInFlight.set(false);
            recordStartMs = SystemClock.elapsedRealtime();
            lastRect = new Rect(rect);
            lastViewW = view.getWidth();
            lastViewH = view.getHeight();
            holdUntil = 0;
            recordingApp = activity.getApplicationContext();
            border = new RecordingBorder(activity, view);
            border.follow(rect);

            if (onStateChanged != null) onStateChanged.run();
            scheduleNextFrame(activity);
            MAIN.removeCallbacks(TICK);
            MAIN.postDelayed(TICK, 1000);
        } catch (Exception e) {
            Log.e(TAG, "viewport recording start failed", e);
            cleanupEncoder(true);
            Toast.makeText(activity, "Couldn't start recording", Toast.LENGTH_SHORT).show();
        }
    }

    static void stopRecording(MainActivity activity, boolean notifyUser) {
        if (!recording.compareAndSet(true, false)) return;
        MAIN.removeCallbacks(TICK);
        if (border != null) border.remove();
        border = null;
        if (onStateChanged != null) onStateChanged.run();

        final Context app = recordingApp;
        final Handler h = copyHandler;
        final Runnable finalizeWork = () -> {
            File out = tempVideo;
            boolean ok = finishEncoder();
            if (ok && out != null && out.isFile() && out.length() > 0 && app != null) {
                String saved = saveMp4(app, out);
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                if (notifyUser) {
                    MAIN.post(() -> Toast.makeText(app,
                            saved != null ? "Recording saved: " + saved : "Couldn't save recording",
                            Toast.LENGTH_SHORT).show());
                }
            } else {
                if (out != null) //noinspection ResultOfMethodCallIgnored
                    out.delete();
                if (notifyUser && app != null) {
                    MAIN.post(() -> Toast.makeText(app, "Recording failed", Toast.LENGTH_SHORT).show());
                }
            }
        };

        if (h != null) {
            h.post(finalizeWork);
        } else {
            IO.execute(finalizeWork);
        }
    }

    /** The place is left: the recording ends here, and is saved. */
    static void detach(MainActivity activity) {
        stopRecording(activity, true);
        chromeRemoved();
    }

    /** The bars are taken down, often only to be built again (a theme change): the recording goes on. */
    static void chromeRemoved() {
        onStateChanged = null;
        onTick = null;
    }

    /** Where a W x H picture goes in the video: whole, in the middle, in its own shape. The video's size is set as it
     *  starts, so a phone turned or a panel resized meanwhile leaves black bars rather than a stretched picture. */
    static int[] fitted(int w, int h, int videoW, int videoH) {
        // (Its size is rounded to 16s: a picture within that of the video's shape fills it, without hairline bars.)
        if (Math.abs((float) w * videoH / ((float) h * videoW) - 1) < 0.03f) return new int[] {0, 0, videoW, videoH};
        float k = Math.min((float) videoW / w, (float) videoH / h);
        int fw = Math.round(w * k), fh = Math.round(h * k), x = (videoW - fw) / 2, y = (videoH - fh) / 2;
        return new int[] {x, y, x + fw, y + fh};
    }

    /** The red line round the part of the screen being recorded. Its own view over Studio's surface, which alone is
     *  copied, so it is never in the video. */
    private static final class RecordingBorder extends View {
        private final LorieView studio;
        private final Paint line = new Paint();
        private Rect asked = new Rect();   // (the capture thread's)
        private final Rect shown = new Rect();

        RecordingBorder(Context ctx, LorieView studio) {
            super(ctx);
            this.studio = studio;
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(Math.round(2 * ctx.getResources().getDisplayMetrics().density));
            line.setColor(0xFFE53935);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            ViewGroup parent = (ViewGroup) studio.getParent();   // right over the picture: under the bars and menus
            parent.addView(this, parent.indexOfChild(studio) + 1, new ViewGroup.LayoutParams(-1, -1));
        }

        /** With every frame, on any thread: moves with the viewport (turned, resized, put away: null). */
        void follow(Rect rect) {
            Rect now = rect == null ? new Rect() : new Rect(rect);
            if (now.equals(asked)) return;
            asked = now;
            MAIN.post(() -> {
                shown.set(now);
                invalidate();
            });
        }

        void remove() {
            if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (shown.isEmpty()) return;
            float in = line.getStrokeWidth() / 2, x = studio.getLeft() - getLeft(), y = studio.getTop() - getTop();
            canvas.drawRect(x + shown.left + in, y + shown.top + in, x + shown.right - in, y + shown.bottom - in, line);
        }
    }

    private static void scheduleNextFrame(MainActivity activity) {
        Handler h = copyHandler;
        if (!recording.get() || h == null) return;
        h.postDelayed(() -> captureFrame(activity), FRAME_MS);
    }

    /** Whether the viewport has been where it is long enough for Studio's picture to fit it. */
    private static boolean settled(LorieView view, Rect rect) {
        long now = SystemClock.elapsedRealtime();
        int w = view.getWidth(), h = view.getHeight();
        if (w != lastViewW || h != lastViewH) {
            lastViewW = w;
            lastViewH = h;
            holdUntil = now + TURN_HOLD_MS;
        }
        if (!rect.equals(lastRect)) {
            lastRect = new Rect(rect);
            holdUntil = Math.max(holdUntil, now + MOVE_HOLD_MS);
        }
        if (TurnCover.up())   // (the still over the view until Studio's new picture is in; seen up to 2.5 s after a turn)
            holdUntil = Math.max(holdUntil, now + MOVE_HOLD_MS);
        return now >= holdUntil;
    }

    private static void captureFrame(MainActivity activity) {
        if (!recording.get() || activity == null || activity.isDestroyed()) return;
        if (!copyInFlight.compareAndSet(false, true)) {
            scheduleNextFrame(activity);
            return;
        }
        LorieView view = activity.getLorieView();
        Rect rect = viewportRect(view);
        RecordingBorder around = border;
        if (around != null) around.follow(rect);
        if (rect == null || !view.isShown() || !view.getHolder().getSurface().isValid() || !settled(view, rect)) {
            copyInFlight.set(false);
            scheduleNextFrame(activity);
            return;
        }
        if (frameBuffer == null || frameBuffer.getWidth() != rect.width() || frameBuffer.getHeight() != rect.height()) {
            if (frameBuffer != null) frameBuffer.recycle();
            frameBuffer = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
        }
        final Bitmap target = frameBuffer;
        try {
            PixelCopy.request(view, rect, target, result -> {
                try {
                    Rect after = viewportRect(view);   // (moved while it was copied: not that frame)
                    if (result == PixelCopy.SUCCESS && recording.get() && inputSurface != null
                            && after != null && settled(view, after)) {
                        Canvas c = inputSurface.lockCanvas(null);
                        try {
                            c.drawColor(Color.BLACK);
                            int[] at = fitted(target.getWidth(), target.getHeight(), encW, encH);
                            c.drawBitmap(target, null, new Rect(at[0], at[1], at[2], at[3]), SMOOTH);
                        } finally {
                            inputSurface.unlockCanvasAndPost(c);
                        }
                        drainEncoder(false);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "frame encode failed", e);
                } finally {
                    copyInFlight.set(false);
                    scheduleNextFrame(activity);
                }
            }, copyHandler);
        } catch (Exception e) {
            copyInFlight.set(false);
            scheduleNextFrame(activity);
        }
    }

    private static void drainEncoder(boolean eos) {
        MediaCodec codec = encoder;
        if (codec == null) return;
        if (eos) {
            try { codec.signalEndOfInputStream(); } catch (Exception ignored) {}
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIndex = codec.dequeueOutputBuffer(info, eos ? 10_000 : 0);
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!eos) break;
                break;
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxerStarted) {
                    videoTrack = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (outIndex >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(outIndex);
                if (buf != null && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        && info.size > 0 && muxerStarted && videoTrack >= 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    muxer.writeSampleData(videoTrack, buf, info);
                }
                codec.releaseOutputBuffer(outIndex, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    private static boolean finishEncoder() {
        boolean ok = false;
        try {
            drainEncoder(true);
            ok = muxerStarted;
        } catch (Exception e) {
            Log.w(TAG, "finishEncoder failed", e);
        } finally {
            cleanupEncoder(false);
        }
        return ok;
    }

    private static void cleanupEncoder(boolean deleteTemp) {
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
        try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) {}
        try { if (muxer != null) { if (muxerStarted) muxer.stop(); muxer.release(); } } catch (Exception ignored) {}
        encoder = null;
        inputSurface = null;
        muxer = null;
        videoTrack = -1;
        muxerStarted = false;
        if (frameBuffer != null) { frameBuffer.recycle(); frameBuffer = null; }
        if (copyThread != null) { copyThread.quitSafely(); copyThread = null; copyHandler = null; }
        if (deleteTemp && tempVideo != null) {
            //noinspection ResultOfMethodCallIgnored
            tempVideo.delete();
        }
        tempVideo = null;
    }

    /** Computes H.264-safe 16-aligned dimensions preserving aspect ratio within maxDim. */
    static int[] alignedSize(int w, int h, int maxDim) {
        float scale = 1f;
        int longest = Math.max(w, h);
        if (longest > maxDim) scale = (float) maxDim / longest;
        int aw = Math.max(64, (Math.round(w * scale) / 16) * 16);
        int ah = Math.max(64, (Math.round(h * scale) / 16) * 16);
        return new int[] {aw, ah};
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    private static String savePng(Context ctx, Bitmap bmp) {
        String name = "VoidStudio_" + timestamp() + ".png";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + FOLDER);
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return null;
                try (OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null || !bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null;
                }
                return "Pictures/" + FOLDER + "/" + name;
            } else {
                File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), FOLDER);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File f = new File(dir, name);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null;
                }
                return f.getName();
            }
        } catch (IOException e) {
            Log.w(TAG, "savePng failed", e);
            return null;
        }
    }

    private static String saveMp4(Context ctx, File src) {
        String name = "VoidStudio_" + timestamp() + ".mp4";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER);
                Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return null;
                try (InputStream in = new FileInputStream(src); OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null) return null;
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                }
                return "Movies/" + FOLDER + "/" + name;
            } else {
                File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), FOLDER);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File dst = new File(dir, name);
                try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                }
                return dst.getName();
            }
        } catch (IOException e) {
            Log.w(TAG, "saveMp4 failed", e);
            return null;
        }
    }

    private static void flashShutter(MainActivity activity, LorieView view, Rect rect) {
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup)) return;
        ViewGroup root = (ViewGroup) decor;
        View flash = new View(activity);
        flash.setBackgroundColor(0xAAFFFFFF);
        int[] loc = new int[2];
        view.getLocationInWindow(loc);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(rect.width(), rect.height());
        lp.leftMargin = loc[0] + rect.left;
        lp.topMargin = loc[1] + rect.top;
        root.addView(flash, lp);
        flash.animate().alpha(0f).setDuration(200).withEndAction(() -> root.removeView(flash)).start();
    }

    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            if (!recording.get()) return;
            if (onTick != null) onTick.run();
            // Just past the next whole second of the recording, so the shown time never skips one.
            MAIN.postDelayed(this, 1000 - (SystemClock.elapsedRealtime() - recordStartMs) % 1000 + 5);
        }
    };

    /** Crisp camera icon for Screenshot ribbon button. */
    static Bitmap screenshotIcon(Context ctx, int sizePx, boolean dark) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1.5f, sizePx * 0.08f));
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(dark ? 0xFFE6E9F0 : 0xFF2B2F38);
        float pad = sizePx * 0.12f;
        c.drawRoundRect(new RectF(pad, sizePx * 0.26f, sizePx - pad, sizePx * 0.80f), sizePx * 0.12f, sizePx * 0.12f, p);
        c.drawRect(new RectF(sizePx * 0.34f, sizePx * 0.16f, sizePx * 0.66f, sizePx * 0.26f), p);
        c.drawCircle(sizePx * 0.50f, sizePx * 0.53f, sizePx * 0.15f, p);
        return bmp;
    }

    /** Crisp record/stop icon for Record ribbon button. */
    static Bitmap recordIcon(Context ctx, int sizePx, boolean dark, boolean active) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Math.max(1.5f, sizePx * 0.08f));
        ring.setColor(active ? 0xFFE53935 : (dark ? 0xFFE6E9F0 : 0xFF2B2F38));
        c.drawCircle(sizePx * 0.5f, sizePx * 0.5f, sizePx * 0.36f, ring);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFE53935);
        if (active) {
            float s = sizePx * 0.16f;
            c.drawRoundRect(new RectF(sizePx * 0.5f - s, sizePx * 0.5f - s, sizePx * 0.5f + s, sizePx * 0.5f + s),
                    sizePx * 0.04f, sizePx * 0.04f, fill);
        } else {
            c.drawCircle(sizePx * 0.5f, sizePx * 0.5f, sizePx * 0.20f, fill);
        }
        return bmp;
    }
}

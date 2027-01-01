package player.studiodroid.settings;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

import player.studiodroid.runtime.Runtime;

/** Files that go with a message. Each is copied to where the assistants work, so whatever can't be sent as what it is
 *  (a picture, text, sound) is still a file they can open. */
final class AiFiles {
    private static final String FOLDER = "/root/studio-assistant/attachments";
    private static final long MAX = 50L << 20, KEEP = 30L * 24 * 3600 * 1000;
    private static final int MAX_TEXT = 200_000, MAX_SIDE = 1568;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();

    static final class Attached {
        final String name, mime;
        final File file;
        /** Pictures: a small one to show. */
        Bitmap thumb;
        /** A recording: sent as sound only. */
        boolean voice;
        private String image, audio, text;

        /** The picture as it is sent; null: it isn't one. */
        Bitmap picture() {
            byte[] b = image == null ? null : Base64.decode(image, Base64.NO_WRAP);
            return b == null ? null : BitmapFactory.decodeByteArray(b, 0, b.length);
        }

        private Attached(String name, String mime, File file) {
            this.name = name;
            this.mime = mime;
            this.file = file;
        }

        /** As a part of an ACP message, in the best form an assistant that takes IMAGES, AUDIO, EMBEDDED understands. */
        JSONObject block(boolean images, boolean sound, boolean embedded) {
            String uri = "file://" + FOLDER + "/" + Uri.encode(file.getName());
            try {
                if (image != null && images)
                    return new JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", image);
                if (audio != null && sound)
                    return new JSONObject().put("type", "audio").put("mimeType", mime).put("data", audio);
                if (text != null && embedded)
                    return new JSONObject().put("type", "resource").put("resource",
                            new JSONObject().put("uri", uri).put("mimeType", mime).put("text", text));
                return new JSONObject().put("type", "resource_link").put("uri", uri).put("name", name)
                        .put("mimeType", mime).put("size", file.length());
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Waiting for the next message. */
    static final List<Attached> PENDING = new ArrayList<>();
    static Runnable changed = () -> {};
    /** Being copied: the next message waits for them. */
    static int coming;

    private AiFiles() {}

    static List<Attached> take() {
        List<Attached> l = new ArrayList<>(PENDING);
        PENDING.clear();
        changed.run();
        return l;
    }

    static void drop(Attached a) {
        PENDING.remove(a);
        //noinspection ResultOfMethodCallIgnored
        a.file.delete();
        changed.run();
    }

    static void add(Context ctx, Uri from) {
        add(ctx, from, null, null);
    }

    /** On the main thread. MIME: if FROM's owner doesn't say. DONE: it was read, or can't be. */
    static void add(Context ctx, Uri from, String mime, Runnable done) {
        Context app = ctx.getApplicationContext();
        coming++;
        changed.run();
        WORK.execute(() -> {
            try {
                Attached a = copy(app, from, mime);
                MAIN.post(() -> {
                    coming--;
                    PENDING.add(a);
                    changed.run();
                });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                Log.w("StudioDroid", "attachment", e);
                String why = e instanceof TooBig ? "That file is larger than 50 MB."
                        : mime != null ? "Couldn't get that picture. Copy it again, then paste." : "Couldn't read that file.";
                MAIN.post(() -> {
                    coming--;
                    changed.run();
                    Toast.makeText(app, why, Toast.LENGTH_LONG).show();
                });
            } finally {
                if (done != null) done.run();
            }
        });
    }

    private static final class TooBig extends IOException {}

    private static Attached copy(Context ctx, Uri from, String said) throws IOException {
        String name = null, mime = ctx.getContentResolver().getType(from);
        if (mime == null) mime = said;
        try (Cursor c = ctx.getContentResolver().query(from, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        }
        // (browsers name what they copy by numbers)
        boolean pasted = said != null && (name == null || name.matches("(?i)[0-9a-f_-]{10,}(\\.[a-z0-9]+)?"));
        if (name == null || pasted) {
            String ext = mime == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            name = (mime != null && mime.startsWith("image/") ? pasted ? "Pasted picture" : "Picture" : "file") + (ext == null ? "" : "." + ext);
        }
        if (mime == null) {
            String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime == null) mime = "application/octet-stream";
        }
        File to = place(ctx, name);
        try (InputStream in = ctx.getContentResolver().openInputStream(from); OutputStream out = Files.newOutputStream(to.toPath())) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[65536];
            long all = 0;
            for (int n; (n = in.read(buf)) >= 0; all += n) {
                if (all + n > MAX) throw new TooBig();
                out.write(buf, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            to.delete();
            throw e;
        }
        Attached a = new Attached(name, mime, to);
        if (mime.startsWith("image/")) picture(a);
        else if (to.length() <= MAX_TEXT) a.text = text(to);
        return a;
    }

    private static File place(Context ctx, String name) throws IOException {
        File dir = new File(Runtime.rootfs(ctx), FOLDER.substring(1));
        Files.createDirectories(dir.toPath());
        File[] old = dir.listFiles();
        if (old != null) for (File f : old)
            //noinspection ResultOfMethodCallIgnored
            if (f.lastModified() < System.currentTimeMillis() - KEEP) f.delete();
        String safe = name.replaceAll("[^\\p{L}\\p{N}._ -]", "_").replaceFirst("^\\.+", "_");
        if (safe.length() > 100) safe = safe.substring(safe.length() - 100);
        File f = new File(dir, safe);
        for (int i = 2; f.exists(); i++) f = new File(dir, i + "-" + safe);
        return f;
    }

    /** Turned upright and no larger than the models look at; one Android can't read stays a file. */
    private static void picture(Attached a) {
        Bitmap b;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(a.file), (d, info, s) -> {
                    d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight(), side = Math.max(w, h);
                    if (side > MAX_SIDE) d.setTargetSize(Math.max(1, w * MAX_SIDE / side), Math.max(1, h * MAX_SIDE / side));
                });
            } else {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(a.file.getPath(), o);
                o.inSampleSize = 1;
                while (Math.max(o.outWidth, o.outHeight) / o.inSampleSize > MAX_SIDE) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                b = BitmapFactory.decodeFile(a.file.getPath(), o);
            }
        } catch (IOException e) {
            return;
        }
        if (b == null) return;
        // (JPEG has no transparency: white under it, not black)
        Bitmap flat = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
        flat.eraseColor(0xffffffff);
        new android.graphics.Canvas(flat).drawBitmap(b, 0, 0, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        flat.compress(Bitmap.CompressFormat.JPEG, 88, out);
        a.image = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        float k = Math.min(1, 480f / Math.max(b.getWidth(), b.getHeight()));
        a.thumb = Bitmap.createScaledBitmap(flat, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
    }

    private static String text(File f) throws IOException {
        byte[] b = Files.readAllBytes(f.toPath());
        for (byte x : b) if (x == 0) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** A recording (AiVoice), as WAV. */
    static Attached voice(Context ctx, byte[] wav, int seconds) throws IOException {
        File f = place(ctx, "voice.wav");
        Files.write(f.toPath(), wav);
        Attached a = new Attached(String.format(Locale.ROOT, "Voice message · %d:%02d", seconds / 60, seconds % 60), "audio/wav", f);
        a.voice = true;
        a.audio = Base64.encodeToString(wav, Base64.NO_WRAP);
        return a;
    }
}

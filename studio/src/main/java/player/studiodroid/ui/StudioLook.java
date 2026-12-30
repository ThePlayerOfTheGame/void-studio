package player.studiodroid.ui;

import player.studiodroid.overlay.TouchVisuals;
import player.studiodroid.runtime.Runtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * Studio's own start-page look, read from the installed Studio (as TouchVisuals reads its thumbstick
 * sprite): Builder Sans, the Start page's icons (studio_svg_textures/Lua/StartPage/Dark or Light) and its pictures
 * (StudioContent/textures/StartPage: the quick-tour banner, the Discover Studio tiles, the logo lockup).
 * Anything missing (no Studio yet, a newer build that moved a file) is null and the caller keeps its own.
 */
public final class StudioLook {
    private static File version;
    private static final Map<String, Typeface> fonts = new HashMap<>();
    private static final Map<String, Bitmap> images = new HashMap<>();

    private StudioLook() {}

    /** Release StartPage screenshots/icons while Studio is actively editing or under memory pressure. */
    public static synchronized void clearCache() {
        images.clear();
        version = null;
    }

    /** The newest installed Studio version folder, or null. */
    private static synchronized File version(Context ctx) {
        if (version != null && version.isDirectory()) return version;
        File versions = new File(Runtime.rootfs(ctx), "root/prefix/drive_c/users/user/AppData/Local/Roblox/Versions");
        File[] dirs = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-")
                && new File(f, "content/fonts").isDirectory());
        if (dirs == null || dirs.length == 0) return null;
        java.util.Arrays.sort(dirs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return version = dirs[0];
    }

    /** Builder Sans: "Regular", "Medium", "Bold" or "ExtraBold". */
    public static synchronized Typeface font(Context ctx, String weight) {
        if (fonts.containsKey(weight)) return fonts.get(weight);
        Typeface t = null;
        File v = version(ctx);
        File f = v == null ? null : new File(v, "content/fonts/BuilderSans-" + weight + ".otf");
        if (f != null && f.isFile()) {
            try {
                t = Typeface.createFromFile(f);
            } catch (RuntimeException ignored) {
                // A damaged font file: the system font stays.
            }
        }
        fonts.put(weight, t);
        return t;
    }

    /** A Start page icon in the app's theme (StudioTheme), e.g. "Medium/Home", at the density closest to the screen's. */
    public static Bitmap icon(Context ctx, String name) {
        float density = ctx.getResources().getDisplayMetrics().density;
        String suffix = density >= 2.5f ? "@3x" : density >= 1.5f ? "@2x" : "";
        String dir = "content/studio_svg_textures/Lua/StartPage/" + (StudioTheme.dark(ctx) ? "Dark/" : "Light/");
        Bitmap b = image(ctx, dir + name + suffix + ".png", 0);
        return b != null ? b : image(ctx, dir + name + ".png", 0);
    }

    /** A Start page picture (StudioContent/textures/StartPage/NAME.png), scaled down to maxWidth. */
    public static Bitmap picture(Context ctx, String name, int maxWidth) {
        return image(ctx, "StudioContent/textures/StartPage/" + name + ".png", maxWidth);
    }

    /** Any picture of the installed Studio's, by its path in the version folder; not kept here (null: none there). */
    public static Bitmap file(Context ctx, String path) {
        File v = version(ctx);
        File f = v == null ? null : new File(v, path);
        return f != null && f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
    }

    private static synchronized Bitmap image(Context ctx, String path, int maxWidth) {
        String key = path + "@" + maxWidth;
        if (images.containsKey(key)) return images.get(key);
        Bitmap b = null;
        File v = version(ctx);
        File f = v == null ? null : new File(v, path);
        if (f != null && f.isFile()) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            if (maxWidth > 0) {
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), o);
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= maxWidth) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
            }
            b = BitmapFactory.decodeFile(f.getPath(), o);
        }
        images.put(key, b);
        return b;
    }
}

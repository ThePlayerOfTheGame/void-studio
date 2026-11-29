package player.studiodroid.overlay;

import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.runtime.Runtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Plugins > Plugins Folder on the phone: Studio's own item opens Wine's desktop file browser on the folder, which is
 * neither usable by touch nor able to reach the phone's files. The app lists the folder's plugins instead, adds one
 * picked with Android's picker (FilePickerActivity "addplugin"), and removes one on a tap. Studio reads the folder
 * only when it starts (a file added or changed while it runs was not picked up on the phone), so the sheet says a
 * change applies from the next place opened. The app's own plugins (StudioDroid*) are not listed.
 */
public final class PluginsFolder {
    private PluginsFolder() {}

    public static File folder(Context context) {
        return new File(Runtime.rootfs(context), "root/prefix/drive_c/users/user/AppData/Local/Roblox/Plugins");
    }

    /** A file Studio loads as a plugin. */
    public static boolean isPlugin(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".rbxm") || n.endsWith(".rbxmx") || n.endsWith(".lua") || n.endsWith(".luau");
    }

    static List<File> plugins(Context context) {
        File[] files = folder(context).listFiles();
        List<File> out = new ArrayList<>();
        if (files == null) return out;
        Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : files)
            if (f.isFile() && isPlugin(f.getName()) && !f.getName().startsWith("StudioDroid")) out.add(f);
        return out;
    }

    public static void show(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        List<File> plugins = plugins(activity);
        String[] names = new String[plugins.size()];
        for (int i = 0; i < names.length; i++) names[i] = plugins.get(i).getName();
        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle("Plugins Folder")
                .setPositiveButton("Add plugin file…", (d, w) -> activity.startActivity(
                        new Intent(activity, FilePickerActivity.class)
                                .putExtra(FilePickerActivity.EXTRA_ACTION, "addplugin")))
                .setNegativeButton("Close", null);
        if (names.length == 0)
            b.setMessage("No local plugins yet. Add a .rbxm, .rbxmx or .lua plugin file: Studio loads it the next time it opens a place.");
        else {
            b.setItems(names, (d, which) -> confirmRemove(activity, plugins.get(which)));
            b.setTitle("Plugins Folder · tap one to remove it");
        }
        b.show();
    }

    private static void confirmRemove(Activity activity, File plugin) {
        new AlertDialog.Builder(activity)
                .setTitle("Remove " + plugin.getName() + "?")
                .setMessage("It is deleted from the Plugins folder. Studio stops loading it from the next place you open.")
                .setPositiveButton("Remove", (d, w) -> {
                    boolean gone = plugin.delete();
                    Toast.makeText(activity, gone ? "Removed " + plugin.getName() : "Couldn't remove " + plugin.getName(),
                            Toast.LENGTH_SHORT).show();
                    show(activity);
                })
                .setNegativeButton("Cancel", (d, w) -> show(activity))
                .show();
    }
}

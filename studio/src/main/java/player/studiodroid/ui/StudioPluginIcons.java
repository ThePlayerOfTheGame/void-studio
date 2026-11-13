package player.studiodroid.ui;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;

/** Theme-specific built-in plugin icons, read from the user's Studio installation, never recoloured or bundled. */
public final class StudioPluginIcons {
    private StudioPluginIcons() {}

    /** Null for third-party actions or a Studio installation without the themed assets. */
    public static File find(File versions, String action, boolean dark) {
        String resource;
        if ("Manage Plugins".equals(action)) resource = "ManagePlugins";
        else if ("Plugins Folder".equals(action)) resource = "PluginsFolder";
        else return null;

        File[] installed = versions.listFiles(f -> f.isDirectory() && f.getName().startsWith("version-"));
        if (installed == null) return null;
        Arrays.sort(installed, Comparator.comparingLong(File::lastModified).reversed());
        for (File version : installed) {
            File widgets = new File(version, "content/studio_svg_textures/Shared/WidgetIcons/"
                    + (dark ? "Dark" : "Light"));
            for (String size : new String[] {"Large", "Standard"}) {
                for (String scale : new String[] {"@2x", "@3x", ""}) {
                    File icon = new File(widgets, size + "/" + resource + scale + ".png");
                    if (icon.isFile()) return icon;
                }
            }
        }
        return null;
    }
}

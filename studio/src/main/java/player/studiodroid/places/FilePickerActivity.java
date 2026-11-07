package player.studiodroid.places;

import player.studiodroid.overlay.MobileOverlay;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.runtime.RuntimeService;
import player.studiodroid.runtime.XServerService;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Android's document picker for Studio's file commands: "openfile" opens the picked place; "import" and
 * "importmodel" (File > Import / Import Roblox Model) copy the file into the runtime and have fill.py answer
 * Studio's own file dialog with it ("fileimport ITEM|PATH"); "export" saves a file Studio wrote under /tmp
 * (EXTRA_FILE: File > Export as .obj / glTF, Download a Copy) where the user picks.
 */
public class FilePickerActivity extends Activity {
    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_FILE = "file";
    private static final int PICK = 42, SAVE = 43;
    private static final String TAG = "StudioDroid";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null)
            return;   // recreated while the picker is up: its result still comes here
        if ("export".equals(getIntent().getStringExtra(EXTRA_ACTION))) {
            File file = exported();
            if (file == null) {
                finish();
                return;
            }
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mimeType(file.getName()))
                    .putExtra(Intent.EXTRA_TITLE, file.getName()), SAVE);
            return;
        }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*");
        startActivityForResult(picker, PICK);
    }

    /** The file to export: under the runtime's /tmp (the app's tmp directory), else null. */
    private File exported() {
        String path = getIntent().getStringExtra(EXTRA_FILE);
        if (path == null || !path.startsWith("/tmp/") || path.contains(".."))
            return null;
        File file = new File(XServerService.tmpDir(this), path.substring(5));
        return file.isFile() ? file : null;
    }

    private static String mimeType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".glb")) return "model/gltf-binary";
        if (n.endsWith(".gltf")) return "model/gltf+json";
        if (n.endsWith(".obj")) return "model/obj";
        return "application/octet-stream";
    }

    private void save(Uri uri) {
        File file = exported();
        try (InputStream in = new java.io.FileInputStream(file);
             java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null)
                throw new IllegalStateException("the chosen file could not be written");
            copy(in, out);
            android.widget.Toast.makeText(this, "Saved " + displayName(uri), android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e(TAG, "cannot save the exported file", e);
            android.widget.Toast.makeText(this, "Couldn't save the file", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static void copy(InputStream in, java.io.OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) >= 0; ) {
            if (n > 0)
                out.write(buf, 0, n);
        }
    }

    /** Back to the open place: the display is in its own task, so finishing alone shows the place list. */
    private void backToStudio() {
        startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent result) {
        super.onActivityResult(requestCode, resultCode, result);
        String action = getIntent().getStringExtra(EXTRA_ACTION);
        boolean inPlace = "export".equals(action) || "import".equals(action) || "importmodel".equals(action);
        if (resultCode != RESULT_OK || result == null || result.getData() == null) {
            if (inPlace)
                backToStudio();
            else
                finish();
            return;
        }
        if (requestCode == SAVE) {
            save(result.getData());
            backToStudio();
            return;
        }
        if (requestCode != PICK) {
            finish();
            return;
        }
        Uri uri = result.getData();
        if ("import".equals(action) || "importmodel".equals(action)) {
            importFile(uri, "import".equals(action) ? "Import" : "Import Roblox Model");
            backToStudio();
            return;
        }
        try {
            String name = displayName(uri);
            File root = new File(Runtime.rootfs(this), "root/imports");
            if (!root.mkdirs() && !root.isDirectory())
                throw new IllegalStateException("cannot create imports directory");
            String safe = safeName(name);
            File target = new File(root, System.currentTimeMillis() + "-" + safe);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(target)) {
                if (in == null)
                    throw new IllegalStateException("the selected file could not be opened");
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) >= 0; ) {
                    if (n > 0)
                        out.write(buf, 0, n);
                }
            }
            MobileOverlay.enabled = true;
            MobileOverlay.uiReady = false;
            MobileOverlay.beginPlace();
            MobileOverlay.opening = name;
            MobileOverlay.keepAwake(this, 10 * 60_000);
            startForegroundService(new Intent(this, RuntimeService.class)
                    .setAction(RuntimeService.ACTION_OPEN)
                    .putExtra("target", "/root/imports/" + target.getName()));
            startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (Exception e) {
            Log.e(TAG, "cannot import selected file", e);
        }
        finish();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0 && c.getString(col) != null)
                    return c.getString(col);
            }
        }
        String path = uri.getLastPathSegment();
        return path == null ? "Imported place" : path;
    }

    /** Copies the picked file into /root/imports (its own name and extension) and has fill.py hand it to
     *  Studio's File > ITEM file dialog, in the open place. */
    private void importFile(Uri uri, String item) {
        try {
            String name = displayName(uri).replaceAll("[^A-Za-z0-9._-]", "_");
            if (name.isEmpty() || name.startsWith("."))
                name = "import" + name;
            File root = new File(Runtime.rootfs(this), "root/imports");
            if (!root.mkdirs() && !root.isDirectory())
                throw new IllegalStateException("cannot create imports directory");
            File target = new File(root, System.currentTimeMillis() + "-" + name);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(target)) {
                if (in == null)
                    throw new IllegalStateException("the selected file could not be opened");
                copy(in, out);
            }
            MobileOverlay.sendCommand(this, "fileimport " + item + "|/root/imports/" + target.getName());
        } catch (Exception e) {
            Log.e(TAG, "cannot import selected file", e);
            android.widget.Toast.makeText(this, "Couldn't import the file", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static String safeName(String name) {
        String safe = name == null ? "place.rbxl" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty())
            safe = "place.rbxl";
        return safe.toLowerCase(Locale.ROOT).endsWith(".rbxl") || safe.toLowerCase(Locale.ROOT).endsWith(".rbxlx")
                ? safe : safe + ".rbxl";
    }
}

package player.studiodroid;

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

/** Uses Android's current document picker for Studio's Open and Import commands. */
public class FilePickerActivity extends Activity {
    static final String EXTRA_ACTION = "action";
    private static final int PICK = 42;
    private static final String TAG = "StudioDroid";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*");
        startActivityForResult(picker, PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent result) {
        super.onActivityResult(requestCode, resultCode, result);
        if (requestCode != PICK || resultCode != RESULT_OK || result == null || result.getData() == null) {
            finish();
            return;
        }
        Uri uri = result.getData();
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

    private static String safeName(String name) {
        String safe = name == null ? "place.rbxl" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty())
            safe = "place.rbxl";
        return safe.toLowerCase(Locale.ROOT).endsWith(".rbxl") || safe.toLowerCase(Locale.ROOT).endsWith(".rbxlx")
                ? safe : safe + ".rbxl";
    }
}

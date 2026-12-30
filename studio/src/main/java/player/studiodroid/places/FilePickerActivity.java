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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Locale;

/**
 * Android's document picker for Studio's file commands: "openfile" opens the picked place; "import" and
 * "importmodel" (File > Import / Import Roblox Model) copy the file into the runtime and have fill.py answer
 * Studio's own file dialog with it ("fileimport ITEM|PATH"); "export" saves a file Studio wrote under /tmp
 * (EXTRA_FILE: File > Export as .obj / glTF, Download a Copy) where the user picks. "dialogfile" answers a file dialog
 * Studio or a plugin opened by itself (EXTRA_DIALOG, its X window; EXTRA_TYPES, the extensions it takes): the Terrain
 * Editor's Import, StudioService:PromptImportFiles ("filedialog XID|PATH", or "filedialog XID|cancel").
 */
public class FilePickerActivity extends Activity {
    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_FILE = "file";
    public static final String EXTRA_DIALOG = "dialog", EXTRA_TYPES = "types";
    /** Opened from the open place's File menu (MobileOverlay): cancelled, back to that place, not the place list behind
     *  the picker (File > Open from File took three Backs to get back, the last one onto the home screen). */
    public static final String EXTRA_FROM_PLACE = "fromPlace";
    public static final String EXTRA_RETURN_ONLY = "returnOnly";
    private static final int PICK = 42, SAVE = 43;
    private static final String TAG = "StudioDroid";
    /** Copies run here, not on the UI thread: a large place or model (or one the provider still downloads)
     *  took long enough to freeze the screen. One at a time, in order. */
    private static final java.util.concurrent.ExecutorService copier = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** File > Import's copies are only needed until Studio has read them. */
    private static final long IMPORT_KEEP_MS = 24 * 60 * 60_000L;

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
        if ("dialogfile".equals(getIntent().getStringExtra(EXTRA_ACTION))) {
            String[] mimes = mimeTypes(getIntent().getStringExtra(EXTRA_TYPES));
            if (mimes != null)
                picker.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
        }
        if ("autosaves".equals(getIntent().getStringExtra(EXTRA_ACTION)))   // File > Open Auto Saves: opens on that folder
            picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                    android.provider.DocumentsContract.buildDocumentUri(AutoSavesProvider.AUTHORITY, AutoSavesProvider.ROOT));
        startActivityForResult(picker, PICK);
    }

    /** Keep Studio foregrounded while Wine waits for the path. A separate picker activity
     * can return to the launcher task when the user cancels. */
    public static void showPlaceName(Activity activity, String dialog, String extension, String name) {
        if (name == null || name.isEmpty()) name = "Place";
        name = name.replaceFirst("(?i)_AutoRecovery_\\d+$", "-Recovered")
                .replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]", "_");
        android.widget.EditText placeName = new android.widget.EditText(activity);
        placeName.setSingleLine(true);
        placeName.setHint("Place name");
        placeName.setText(name);
        placeName.selectAll();
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        android.widget.FrameLayout content = new android.widget.FrameLayout(activity);
        content.setPadding(pad, 0, pad, 0);
        content.addView(placeName);
        android.app.AlertDialog prompt = new android.app.AlertDialog.Builder(activity, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("Save to Local Files")
                .setMessage("Saves a new ." + extension + " file. Duplicate names get a number.")
                .setView(content)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", (d, which) -> d.cancel())
                .setOnCancelListener(d -> {
                    answerDialog(activity.getApplicationContext(), dialog, "cancel");
                }).create();
        prompt.setCanceledOnTouchOutside(false);
        prompt.show();
        prompt.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String base = placeName.getText().toString().trim().replaceFirst("(?i)\\.rbxlx?$", "").trim();
            if (!base.matches("[^<>:\"/\\\\|?*\\p{Cntrl}]{1,100}") || base.endsWith(".")
                    || base.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
                placeName.setError("Enter a valid file name of up to 100 characters");
                return;
            }
            answerDialog(activity.getApplicationContext(), dialog, "save:" + base);
            prompt.dismiss();
        });
    }

    private byte[] readUriBytes(Uri uri, int maxBytes) throws java.io.IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("Could not open selected file");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0, n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) throw new java.io.IOException("File exceeds maximum allowed size");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** The file to export: under the runtime's /tmp (the app's tmp directory), else null. */
    private File exported() {
        return checkedExport(this, getIntent().getStringExtra(EXTRA_FILE),
                getIntent().getBooleanExtra(EXTRA_RETURN_ONLY, false));
    }

    public static File checkedExport(android.content.Context context, String path, boolean terminal) {
        if (path == null || !path.startsWith("/tmp/") || path.contains("..") || path.indexOf('\0') >= 0)
            return null;
        if (terminal && !path.matches("/tmp/void-studio-export/void-studio-debug-[A-Za-z0-9-]{1,80}\\.txt"))
            return null;
        try {
            File tmp = XServerService.tmpDir(context).getCanonicalFile();
            File file = new File(tmp, path.substring(5));
            if (!file.equals(file.getCanonicalFile()) || !file.toPath().startsWith(tmp.toPath())
                    || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                return null;
            return file;
        } catch (java.io.IOException | SecurityException e) {
            return null;
        }
    }

    /** The picker's types for a dialog's extensions ("png,jpg"), or null for any file: an extension Android has no
     *  type for (Studio's .rbxm, .fbx...) would hide files the dialog takes. */
    private static String[] mimeTypes(String extensions) {
        if (extensions == null || extensions.isEmpty() || extensions.contains("*"))
            return null;
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String ext : extensions.split(",")) {
            String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
            if (mime == null)
                return null;
            out.add(mime);
        }
        return out.isEmpty() ? null : out.toArray(new String[0]);
    }

    private static String mimeType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".txt")) return "text/plain";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".glb")) return "model/gltf-binary";
        if (n.endsWith(".gltf")) return "model/gltf+json";
        if (n.endsWith(".obj")) return "model/obj";
        return "application/octet-stream";
    }

    /** Off the UI thread. */
    private boolean save(Uri uri) {
        File file = exported();
        if (file == null)
            return false;
        try (InputStream in = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS);
             java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null)
                throw new IllegalStateException("the chosen file could not be written");
            copy(in, out);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "cannot save the exported file", e);
            return false;
        }
    }

    private static void copy(InputStream in, java.io.OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) >= 0; ) {
            if (n > 0)
                out.write(buf, 0, n);
        }
    }

    /** The picker's answer to Studio's file dialog XID (fill.py's POST /filedialog): a command could be overwritten by
     *  the next one (the return to the place sends its own) before fill.py read it, leaving the dialog open. The
     *  command file only when fill.py can't be reached. Off the UI thread. */
    private static void answerDialog(android.content.Context context, String dialog, String answer) {
        Runnable post = () -> {
            byte[] body = (dialog + "|" + answer).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:8791/filedialog").openConnection();
                c.setConnectTimeout(1500);
                c.setReadTimeout(3000);
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.setFixedLengthStreamingMode(body.length);
                try (java.io.OutputStream out = c.getOutputStream()) {
                    out.write(body);
                }
                if (c.getResponseCode() == 204)
                    return;
            } catch (java.io.IOException e) {
                Log.w(TAG, "file dialog answer over HTTP failed", e);
            } finally {
                if (c != null) c.disconnect();
            }
            MobileOverlay.sendCommand(context, "filedialog " + dialog + "|" + answer);
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            new Thread(post, "file dialog answer").start();
        else
            post.run();
    }

    /** Studio's command for a picked file: its type decides, not which of the two menu items was tapped. Studio's 3D
     *  importer only lists a script with an error, and Import Roblox Model can't read a mesh. */
    static String importItem(String action, String path) {
        String name = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (name.matches(".*\\.(luau?|rbxmx?)"))
            return "Import Roblox Model";
        if (name.matches(".*\\.(fbx|obj|gltf|glb)"))
            return "Import";
        return "import".equals(action) ? "Import" : "Import Roblox Model";
    }

    /** Sends File > Import / Import Roblox Model over HTTP so backToStudio() cannot overwrite the command file. */
    private static void postFileImport(android.content.Context context, String item, String path) {
        byte[] body = (item + "|" + path).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:8791/fileimport").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(3000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            if (c.getResponseCode() == 204)
                return;
        } catch (java.io.IOException e) {
            Log.w(TAG, "file import over HTTP failed", e);
        } finally {
            if (c != null) c.disconnect();
        }
        MobileOverlay.sendCommand(context, "fileimport " + item + "|" + path);
    }

    /** A script file's text with plain line ends and no byte order mark; refuses what is not UTF-8 text (an .rbxm). */
    private static String scriptText(byte[] data) throws java.nio.charset.CharacterCodingException {
        String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .decode(java.nio.ByteBuffer.wrap(data)).toString();
        if (text.indexOf('\0') >= 0) throw new java.nio.charset.CharacterCodingException();
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static boolean postPasteScript(byte[] body) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:8791/pastescript").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(3000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            c.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            return c.getResponseCode() == 204;
        } catch (java.io.IOException e) {
            Log.w(TAG, "paste script over HTTP failed", e);
            return false;
        } finally {
            if (c != null) c.disconnect();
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
        boolean returnOnly = getIntent().getBooleanExtra(EXTRA_RETURN_ONLY, false);
        boolean inPlace = !returnOnly && ("export".equals(action) || "import".equals(action) || "importmodel".equals(action)
                || "importscript".equals(action) || "autosaves".equals(action) || "dialogfile".equals(action)
                || "addplugin".equals(action) || "addaddon".equals(action)   // (cancelled from the open place: back to it)
                || getIntent().getBooleanExtra(EXTRA_FROM_PLACE, false));
        String dialog = getIntent().getStringExtra(EXTRA_DIALOG);
        boolean dialogFile = "dialogfile".equals(action) && dialog != null && dialog.matches("\\d{1,20}");
        if (resultCode != RESULT_OK || result == null || result.getData() == null) {
            if (dialogFile)   // (Studio's dialog closed too: it waits for an answer, and holds Studio until then)
                answerDialog(getApplicationContext(), dialog, "cancel");
            if (inPlace)
                backToStudio();
            else
                finish();
            return;
        }
        if (requestCode == SAVE) {
            Uri saveTo = result.getData();
            copier.execute(() -> {
                boolean saved = save(saveTo);
                String name;
                try {
                    name = saved ? displayName(saveTo) : null;
                } catch (RuntimeException e) {
                    name = "the file";
                }
                String shown = name;
                runOnUiThread(() -> {
                    android.widget.Toast.makeText(getApplicationContext(), saved ? "Saved " + shown : "Couldn't save the file",
                            saved ? android.widget.Toast.LENGTH_SHORT : android.widget.Toast.LENGTH_LONG).show();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        if (requestCode != PICK) {
            finish();
            return;
        }
        Uri uri = result.getData();
        if (dialogFile) {
            copier.execute(() -> {
                String path = importFile(uri);
                answerDialog(getApplicationContext(), dialog, path != null ? path : "cancel");
                runOnUiThread(() -> {
                    if (path == null)
                        android.widget.Toast.makeText(getApplicationContext(), "Couldn't open the file", android.widget.Toast.LENGTH_LONG).show();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        if ("addaddon".equals(action)) {   // In-Studio Community Add-ons tab (+ Upload)
            copier.execute(() -> {
                String msg;
                try {
                    String name = displayName(uri);
                    byte[] data = readUriBytes(uri, 2 * 1024 * 1024);
                    player.studiodroid.settings.AddonStore.AddonEntry added =
                            player.studiodroid.settings.AddonStore.installCustomFile(getApplicationContext(), name, data);
                    msg = "Uploaded " + (added != null ? added.name : name);
                } catch (Exception ex) {
                    msg = "Upload failed: " + ex.getMessage();
                }
                final String toastMsg = msg;
                runOnUiThread(() -> {
                    android.widget.Toast.makeText(getApplicationContext(), toastMsg, android.widget.Toast.LENGTH_LONG).show();
                    player.studiodroid.overlay.MobileOverlay.refreshAddonsPanel();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        if ("addplugin".equals(action)) {   // Plugins > Plugins Folder (PluginsFolder)
            copier.execute(() -> {
                String added = addPlugin(uri);
                runOnUiThread(() -> {
                    android.widget.Toast.makeText(getApplicationContext(), added != null ? "Added " + added
                            + ". Studio loads it in a few seconds." : "That isn't a plugin file (.rbxm, .rbxmx or .lua)",
                            android.widget.Toast.LENGTH_LONG).show();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        if ("importcommand".equals(action)) {   // the Command Bar's import button
            copier.execute(() -> {
                String text = null, error = null;
                try {
                    text = scriptText(readUriBytes(uri, player.studiodroid.overlay.CommandBar.MAX_BYTES));
                    if (text.isEmpty()) error = "Selected script file is empty";
                } catch (java.nio.charset.CharacterCodingException ex) {
                    error = "That isn't a text script";
                } catch (Exception ex) {
                    error = "Couldn't read script: " + ex.getMessage();
                }
                final String script = text, errMsg = error;
                runOnUiThread(() -> {
                    if (errMsg != null)
                        android.widget.Toast.makeText(getApplicationContext(), errMsg, android.widget.Toast.LENGTH_LONG).show();
                    else
                        player.studiodroid.overlay.CommandBar.importText(script);
                    if (!isDestroyed()) backToStudio();
                });
            });
            return;
        }
        if ("importscript".equals(action)) {
            copier.execute(() -> {
                String error = null;
                try {
                    byte[] data = readUriBytes(uri, 4 * 1024 * 1024);
                    if (data.length == 0) error = "Selected script file is empty";
                    else if (!postPasteScript(data)) error = "Couldn't send script to Studio";
                } catch (Exception ex) {
                    error = "Couldn't read script: " + ex.getMessage();
                }
                final String errMsg = error;
                runOnUiThread(() -> {
                    if (errMsg != null)
                        android.widget.Toast.makeText(getApplicationContext(), errMsg, android.widget.Toast.LENGTH_LONG).show();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        if ("import".equals(action) || "importmodel".equals(action)) {
            copier.execute(() -> {
                String path = importFile(uri);
                String item = importItem(action, path);
                if (path != null)
                    postFileImport(getApplicationContext(), item, path);
                runOnUiThread(() -> {
                    if (path == null)
                        android.widget.Toast.makeText(getApplicationContext(), "Couldn't import the file", android.widget.Toast.LENGTH_LONG).show();
                    if (!isDestroyed()) {
                        if (returnOnly) finish();
                        else backToStudio();
                    }
                });
            });
            return;
        }
        copier.execute(() -> {
            String[] opened = openFile(uri);
            runOnUiThread(() -> {
                if (!isDestroyed()) {
                    if (opened != null)
                        openPlace(opened[0], opened[1]);
                    else
                        android.widget.Toast.makeText(getApplicationContext(), "Couldn't open the selected file",
                                android.widget.Toast.LENGTH_LONG).show();
                }
                finish();
            });
        });
    }

    /** Copies a picked place into /root/imports; {its name, its path in the runtime}, or null. */
    private String[] openFile(Uri uri) {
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
                copy(in, out);
            }
            return new String[] {name, "/root/imports/" + target.getName()};
        } catch (Exception e) {
            Log.e(TAG, "cannot import selected file", e);
            return null;
        }
    }

    private void openPlace(String name, String path) {
        try {
            if (MobileOverlay.enabled) {
                MobileOverlay.uiReady = false;
                MobileOverlay.beginPlace();
                MobileOverlay.opening = name;
                MobileOverlay.placeName = name;
                MobileOverlay.openingIcon = null;
                MobileOverlay.openingCreator = null;
            }
            MobileOverlay.keepAwake(this, 10 * 60_000);
            startForegroundService(new Intent(this, RuntimeService.class)
                    .setAction(RuntimeService.ACTION_OPEN)
                    .putExtra("target", path));
            startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (Exception e) {
            Log.e(TAG, "cannot open the imported place", e);
        }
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

    /** Copies the picked file into /root/imports (its own name and extension), off the UI thread, for fill.py to
     *  hand to Studio's File > Import dialog; its path in the runtime, or null. */
    private String importFile(Uri uri) {
        try {
            String name = displayName(uri).replaceAll("[^A-Za-z0-9._-]", "_");
            if (name.isEmpty() || name.startsWith("."))
                name = "import" + name;
            File root = new File(Runtime.rootfs(this), "root/imports");
            if (!root.mkdirs() && !root.isDirectory())
                throw new IllegalStateException("cannot create imports directory");
            pruneImports(root);
            // (In a folder of its own: Studio names a script after its file.)
            File folder = new File(root, String.valueOf(System.currentTimeMillis()));
            if (!folder.mkdir())
                throw new IllegalStateException("cannot create the import's folder");
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(new File(folder, name))) {
                if (in == null)
                    throw new IllegalStateException("the selected file could not be opened");
                copy(in, out);
            }
            return "/root/imports/" + folder.getName() + "/" + name;
        } catch (Exception e) {
            Log.e(TAG, "cannot import selected file", e);
            return null;
        }
    }

    /** Copies a picked plugin file into Studio's Plugins folder under its own name; that name, or null. */
    private String addPlugin(Uri uri) {
        try {
            String name = displayName(uri).replaceAll("[\\\\/:*?\"<>|]", "_");
            if (!player.studiodroid.overlay.PluginsFolder.isPlugin(name) || name.startsWith("StudioDroid"))
                return null;
            File dir = player.studiodroid.overlay.PluginsFolder.folder(this);
            if (!dir.mkdirs() && !dir.isDirectory())
                throw new IllegalStateException("cannot create the Plugins folder");
            File part = new File(dir, "." + name + ".part");
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(part)) {
                if (in == null)
                    throw new IllegalStateException("the selected file could not be opened");
                copy(in, out);
            }
            // (Renamed into place whole: Studio would load a half-written file.)
            if (!part.renameTo(new File(dir, name)))
                throw new IllegalStateException("cannot move the plugin into place");
            return name;
        } catch (Exception e) {
            Log.e(TAG, "cannot add the plugin", e);
            return null;
        }
    }

    /**
     * Removes File > Import's old copies (models, meshes: Studio has read them long since). Places opened from a
     * file (.rbxl, .rbxlx) are never removed: Studio saves the user's edits into that very copy.
     */
    private static void pruneImports(File root) {
        File[] files = root.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - IMPORT_KEEP_MS;
        for (File f : files) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory() && n.matches("\\d{13}") && f.lastModified() < cutoff) {   // (importFile's)
                File[] in = f.listFiles();
                for (File old : in == null ? new File[0] : in)
                    if (!old.delete()) Log.w(TAG, "cannot remove old import " + old.getName());
                if (!f.delete()) Log.w(TAG, "cannot remove old import " + n);
                continue;
            }
            if (!f.isFile() || n.endsWith(".rbxl") || n.endsWith(".rbxlx") || n.contains(".rbxl.") || n.contains(".rbxlx."))
                continue;
            if (f.lastModified() < cutoff && !f.delete())
                Log.w(TAG, "cannot remove old import " + f.getName());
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

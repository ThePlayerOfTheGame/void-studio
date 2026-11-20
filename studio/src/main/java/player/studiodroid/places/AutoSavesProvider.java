package player.studiodroid.places;

import player.studiodroid.R;
import player.studiodroid.runtime.Runtime;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Locale;

/**
 * Studio's auto-saves as a read-only location in Android's file picker: they are inside the app's private runtime,
 * where the picker cannot otherwise go. File > Open Auto Saves opens the picker here (FilePickerActivity).
 */
public final class AutoSavesProvider extends DocumentsProvider {
    public static final String AUTHORITY = "player.studiodroid.autosaves", ROOT = "root";
    private static final String[] ROOT_COLUMNS = {Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON};
    private static final String[] DOCUMENT_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};

    @Override
    public boolean onCreate() {
        return true;
    }

    private File folder() {
        return new File(Runtime.rootfs(getContext()),
                "root/prefix/drive_c/users/user/AppData/Local/Roblox/RobloxStudio/AutoSaves");
    }

    /** The file DOCUMENT names (its path under the folder), never one outside it. */
    private File file(String document) throws FileNotFoundException {
        try {
            File base = folder().getCanonicalFile();
            File file = ROOT.equals(document) ? base : new File(base, document).getCanonicalFile();
            if (file.equals(base) || file.getPath().startsWith(base.getPath() + File.separator)) return file;
        } catch (IOException e) {
            throw new FileNotFoundException(document);
        }
        throw new FileNotFoundException(document);
    }

    private static boolean shown(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        return file.isDirectory() || name.endsWith(".rbxl") || name.endsWith(".rbxlx");
    }

    private void add(MatrixCursor out, String document, File file) {
        out.newRow().add(Document.COLUMN_DOCUMENT_ID, document)
                .add(Document.COLUMN_DISPLAY_NAME, ROOT.equals(document) ? "Auto Saves" : file.getName())
                .add(Document.COLUMN_MIME_TYPE, file.isDirectory() ? Document.MIME_TYPE_DIR : "application/octet-stream")
                .add(Document.COLUMN_FLAGS, 0)
                .add(Document.COLUMN_SIZE, file.isDirectory() ? null : file.length())
                .add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor out = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        out.newRow().add(Root.COLUMN_ROOT_ID, ROOT).add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, "Studio Auto Saves").add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.mipmap.void_studio);
        return out;
    }

    @Override
    public Cursor queryDocument(String document, String[] projection) throws FileNotFoundException {
        MatrixCursor out = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        add(out, document, file(document));
        return out;
    }

    @Override
    public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor out = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        File[] files = file(parent).listFiles();
        if (files == null) return out;
        for (File child : files)
            if (shown(child)) add(out, ROOT.equals(parent) ? child.getName() : parent + "/" + child.getName(), child);
        return out;
    }

    @Override
    public boolean isChildDocument(String parent, String document) {
        return ROOT.equals(parent) ? !ROOT.equals(document) : document.startsWith(parent + "/");
    }

    /** The folders down to CHILD: how the picker finds where to open (EXTRA_INITIAL_URI). */
    @Override
    public android.provider.DocumentsContract.Path findDocumentPath(String parent, String child) throws FileNotFoundException {
        file(child);
        java.util.List<String> path = new java.util.ArrayList<>();
        path.add(ROOT);
        if (!ROOT.equals(child)) {
            String walked = "";
            for (String part : child.split("/")) {
                walked = walked.isEmpty() ? part : walked + "/" + part;
                path.add(walked);
            }
        }
        return new android.provider.DocumentsContract.Path(parent == null ? ROOT : null, path);
    }

    @Override
    public ParcelFileDescriptor openDocument(String document, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        File file = file(document);
        if (!file.isFile()) throw new FileNotFoundException(document);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
}

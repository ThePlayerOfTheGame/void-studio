package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.widget.EditText;

/** Where a message is written. Pictures can be pasted into it: from its menu, with Ctrl+V, from the keyboard's clipboard. */
@SuppressLint({"AppCompatCustomView", "ViewConstructor"})
final class AiMessageField extends EditText {
    private final Runnable pasted;

    /** PASTED: something else than text came, and goes with the message. */
    AiMessageField(Context ctx, Runnable pasted) {
        super(ctx);
        this.pasted = pasted;
    }

    /** Says so without reading it: Android tells the user about that. */
    static boolean pictureCopied(Context ctx) {
        ClipboardManager c = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipDescription d = c == null || !c.hasPrimaryClip() ? null : c.getPrimaryClipDescription();
        return d != null && d.hasMimeType("image/*");
    }

    /** False: nothing but text there. */
    static boolean paste(Context ctx) {
        ClipboardManager c = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = c == null ? null : c.getPrimaryClip();
        boolean any = false;
        for (int i = 0; clip != null && i < Math.min(AiAttachActivity.MAX, clip.getItemCount()); i++) {
            Uri uri = clip.getItemAt(i).getUri();
            if (uri == null || !"content".equals(uri.getScheme())) continue;
            String mime = null;
            try {
                mime = ctx.getContentResolver().getType(uri);
            } catch (RuntimeException ignored) {   // (the other app's)
            }
            if (mime == null && clip.getDescription().hasMimeType("image/*")) mime = clip.getDescription().filterMimeTypes("image/*")[0];
            if (mime == null || !mime.startsWith("image/")) continue;
            AiFiles.add(ctx, uri, mime, null);
            any = true;
        }
        return any;
    }

    @Override
    public boolean onTextContextMenuItem(int id) {
        if ((id == android.R.id.paste || id == android.R.id.pasteAsPlainText) && paste(getContext())) {
            pasted.run();
            return true;
        }
        return super.onTextContextMenuItem(id);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        InputConnection to = super.onCreateInputConnection(info);
        if (to == null) return null;
        info.contentMimeTypes = new String[] {"image/*"};
        return new InputConnectionWrapper(to, false) {
            @Override
            public boolean commitContent(InputContentInfo content, int flags, Bundle options) {
                ClipDescription d = content.getDescription();
                if (!d.hasMimeType("image/*")) return super.commitContent(content, flags, options);
                try {
                    if ((flags & INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) content.requestPermission();
                } catch (RuntimeException e) {
                    return false;
                }
                post(() -> {
                    AiFiles.add(getContext(), content.getContentUri(), d.filterMimeTypes("image/*")[0], content::releasePermission);
                    pasted.run();
                });
                return true;
            }
        };
    }
}

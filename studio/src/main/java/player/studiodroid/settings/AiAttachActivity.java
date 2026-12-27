package player.studiodroid.settings;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.widget.Toast;

/** Android's photo or file picker, for the assistants' chat (AiFiles). Nothing of its own to see. */
public class AiAttachActivity extends Activity {
    static final String PHOTOS = "photos";
    private static final int MAX = 10;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;   // (the picker is open already)
        boolean photos = getIntent().getBooleanExtra(PHOTOS, false);
        Intent files = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(photos ? "image/*" : "*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            if (photos && Build.VERSION.SDK_INT >= 33) {
                try {
                    startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                            .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MAX), 1);
                    return;
                } catch (ActivityNotFoundException ignored) {
                }
            }
            startActivityForResult(files, 1);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "This device has no file picker.", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result == RESULT_OK && data != null) {
            ClipData many = data.getClipData();
            for (int i = 0; many != null && i < Math.min(MAX, many.getItemCount()); i++) AiFiles.add(this, many.getItemAt(i).getUri());
            if (many == null && data.getData() != null) AiFiles.add(this, data.getData());
        }
        finish();
    }
}

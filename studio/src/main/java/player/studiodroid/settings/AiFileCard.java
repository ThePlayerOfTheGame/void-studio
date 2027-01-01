package player.studiodroid.settings;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import player.studiodroid.R;

/** An attached file in the assistants' chat: what it is, its name, its size. Pictures show themselves. */
final class AiFileCard {
    private static final List<String> CODE = Arrays.asList("lua", "luau", "json", "toml", "yaml", "yml", "xml", "js", "ts", "py", "html", "css");

    /** Height of a picture above the text field, dp. */
    private static final int TILE = 92;

    private AiFileCard() {}

    /** In a message that was sent. */
    static View sent(AiUi ui, AiFiles.Attached a) {
        if (a.thumb == null) return card(ui, a.name, a.mime, a.file.length());
        ImageView v = new ImageView(ui.ctx);
        v.setImageBitmap(a.thumb);
        v.setAdjustViewBounds(true);
        v.setMaxHeight(ui.px(200));
        v.setMaxWidth(ui.px(240));
        v.setBackground(ui.round(ui.raise, 14));
        v.setClipToOutline(true);
        v.setContentDescription("Look at " + a.name);
        v.setOnClickListener(x -> look(ui, a, null));
        return v;
    }

    /** Waiting above the text field, with a button that takes it out again. */
    static View waiting(AiUi ui, AiFiles.Attached a, Runnable drop) {
        TextView x = ui.text("✕", 12, ui.text, true);
        x.setGravity(Gravity.CENTER);
        x.setContentDescription("Remove " + a.name);
        x.setOnClickListener(v -> drop.run());
        if (a.thumb == null) {
            LinearLayout card = card(ui, a.name, a.mime, a.file.length());
            x.setTextColor(ui.dim);
            x.setTextSize(14);
            card.setPadding(card.getPaddingLeft(), card.getPaddingTop(), 0, card.getPaddingBottom());
            card.addView(x, new LinearLayout.LayoutParams(ui.px(40), -1));
            return card;
        }
        FrameLayout tile = new FrameLayout(ui.ctx);
        ImageView v = new ImageView(ui.ctx);
        v.setImageBitmap(a.thumb);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);   // (only very long or tall ones lose something)
        v.setBackground(ui.round(ui.wash, 14));
        v.setClipToOutline(true);
        v.setContentDescription("Look at " + a.name);
        v.setOnClickListener(y -> look(ui, a, drop));
        int wide = Math.round(ui.px(TILE) * (float) a.thumb.getWidth() / a.thumb.getHeight());
        tile.addView(v, new FrameLayout.LayoutParams(Math.max(ui.px(60), Math.min(ui.px(190), wide)), ui.px(TILE)));
        // (a small mark in a corner a finger can hit)
        GradientDrawable dot = ui.round(0xcc000000, 11);
        x.setTextColor(0xffffffff);
        x.setBackground(new android.graphics.drawable.InsetDrawable(dot, ui.px(14), ui.px(4), ui.px(4), ui.px(14)));
        x.setPadding(ui.px(14), ui.px(4), ui.px(4), ui.px(14));
        x.setTextSize(11);
        tile.addView(x, new FrameLayout.LayoutParams(ui.px(40), ui.px(40), Gravity.TOP | Gravity.END));
        return tile;
    }

    /** One that is being copied. */
    static View coming(AiUi ui) {
        FrameLayout tile = new FrameLayout(ui.ctx);
        tile.setBackground(ui.round(ui.wash, 14));
        tile.setContentDescription("Getting the file");
        ProgressBar p = new ProgressBar(ui.ctx);
        p.setIndeterminateTintList(ColorStateList.valueOf(ui.dim));
        tile.addView(p, new FrameLayout.LayoutParams(ui.px(24), ui.px(24), Gravity.CENTER));
        tile.setMinimumWidth(ui.px(TILE));
        tile.setMinimumHeight(ui.px(TILE));
        return tile;
    }

    /** The picture as large as the screen allows. DROP: takes it out of the message; null: it was sent. */
    private static void look(AiUi ui, AiFiles.Attached a, Runnable drop) {
        Bitmap b = a.picture();
        if (b == null) b = a.thumb;
        Dialog d = new Dialog(ui.ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout all = new LinearLayout(ui.ctx);
        all.setOrientation(LinearLayout.VERTICAL);
        all.setBackgroundColor(0xff101114);
        all.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(ui.ctx);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.px(16), ui.px(8), ui.px(8), ui.px(8));
        LinearLayout words = new LinearLayout(ui.ctx);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = ui.text(a.name, 15, 0xffffffff, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(name);
        words.addView(ui.text(about(ext(a.name), a.file.length()), 12.5f, 0xffa2a4ab, false));
        bar.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        if (drop != null) bar.addView(ui.button("Remove", 0xffff6b6b, 0, v -> {
            d.dismiss();
            drop.run();
        }));
        TextView close = ui.button("✕", 0xffffffff, 0, v -> d.dismiss());
        close.setContentDescription("Close");
        bar.addView(close);
        all.addView(bar);
        ImageView v = new ImageView(ui.ctx);
        v.setImageBitmap(b);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setContentDescription(a.name);
        v.setOnClickListener(x -> d.dismiss());
        all.addView(v, new LinearLayout.LayoutParams(-1, 0, 1));
        d.setContentView(all);
        d.show();
    }

    private static LinearLayout card(AiUi ui, String name, String mime, long bytes) {
        boolean voice = mime.startsWith("audio/"), photo = mime.startsWith("image/");
        String ext = ext(name);
        boolean code = CODE.contains(ext);
        LinearLayout card = new LinearLayout(ui.ctx);
        card.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable back = ui.round(ui.raise, 14);
        back.setStroke(Math.max(1, ui.px(1)), ui.wash);
        card.setBackground(back);
        card.setPadding(ui.px(10), ui.px(10), ui.px(14), ui.px(10));
        card.setMinimumHeight(ui.px(60));

        ImageView icon = new ImageView(ui.ctx);
        icon.setImageResource(voice ? R.drawable.ic_ai_sound : photo ? R.drawable.ic_ai_photo : code ? R.drawable.ic_ai_code : R.drawable.ic_ai_file);
        icon.setImageTintList(ColorStateList.valueOf(0xffffffff));
        icon.setBackground(ui.round(ui.accent, 10));
        icon.setPadding(ui.px(9), ui.px(9), ui.px(9), ui.px(9));
        card.addView(icon, new LinearLayout.LayoutParams(ui.px(40), ui.px(40)));

        LinearLayout words = new LinearLayout(ui.ctx);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView title = line(ui, name, 14, ui.text);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);   // (the ending says what it is)
        words.addView(title);
        words.addView(line(ui, about(ext, bytes), 12, ui.dim));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = ui.px(10);
        card.addView(words, p);
        return card;
    }

    private static TextView line(AiUi ui, String s, float size, int color) {
        TextView t = ui.text(s, size, color, false);
        t.setSingleLine(true);
        t.setMinWidth(ui.px(110));   // (short names: cards under each other look alike)
        t.setMaxWidth(ui.px(170));
        return t;
    }

    private static String ext(String name) {
        int dot = name.lastIndexOf('.');
        String s = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return s.matches("[a-z0-9]{1,5}") ? s : "";
    }

    /** "TXT · 12 KB" */
    private static String about(String ext, long bytes) {
        String size = bytes < 1024 ? bytes + " B" : bytes < 1 << 20 ? Math.round(bytes / 1024f) + " KB"
                : String.format(Locale.ROOT, "%.1f MB", bytes / 1048576f);
        return ext.isEmpty() ? size : ext.toUpperCase(Locale.ROOT) + " · " + size;
    }
}

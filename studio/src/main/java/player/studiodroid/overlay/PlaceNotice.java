package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.x11.MainActivity;

import org.json.JSONException;
import org.json.JSONObject;

import player.studiodroid.runtime.XServerService;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * What the touch plugin has to say over the 3D view ("Select a part first", "Deleted Part" with its Undo), drawn by the
 * app: inside Studio it was blurred with the picture at a low resolution scale. Posted by StudioDroidTouch.luau's
 * tellApp; one at a time, a newer one takes the place of the last.
 */
final class PlaceNotice {
    static final String FILE = "studio-droid-notice.json";
    private static final long SAY_MS = 2800, UNDO_MS = 4000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable HIDE = () -> hide(true);
    private static View shown;

    private PlaceNotice() {}

    static void arrived(MainActivity activity, FrameLayout root) {
        if (root == null) return;
        try {
            JSONObject what = new JSONObject(new String(Files.readAllBytes(
                    new File(XServerService.tmpDir(activity), FILE).toPath()), StandardCharsets.UTF_8));
            show(activity, root, what.optString("text"), what.optString("kind"), what.optBoolean("undo"));
        } catch (IOException | JSONException e) {
            Log.w("PlaceNotice", "notice: " + e);
        }
    }

    private static void show(MainActivity activity, FrameLayout root, String text, String kind, boolean undo) {
        hide(false);
        if (text.isEmpty()) return;
        LinearLayout pill = new LinearLayout(activity);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setClickable(true);
        pill.setMinimumHeight(dp(activity, 40));
        pill.setPadding(dp(activity, 14), 0, dp(activity, undo ? 2 : 16), 0);
        GradientDrawable face = new GradientDrawable();
        face.setColor(MobileOverlay.C_TITLEBAR);
        face.setCornerRadius(dp(activity, 10));
        face.setStroke(Math.max(1, dp(activity, 1)), MobileOverlay.C_BORDER);
        pill.setBackground(face);
        pill.setElevation(dp(activity, 6));

        View dot = new View(activity);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor("ok".equals(kind) || "success".equals(kind) ? 0xff3cb371 : "info".equals(kind) ? 0xff3b8df5 : 0xffe5534b);
        dot.setBackground(round);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(dp(activity, 8), dp(activity, 8));
        at.rightMargin = dp(activity, 10);
        pill.addView(dot, at);

        Rect view = ViewportMenus.viewRect(activity, root);
        int gap = dp(activity, 14), most = Math.min(view.width() - 2 * gap, dp(activity, 380));
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(MobileOverlay.C_TEXT);
        t.setTypeface(MobileOverlay.uiFont(activity));
        t.setMaxLines(undo ? 1 : 4);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setPadding(0, dp(activity, 8), 0, dp(activity, 8));
        pill.addView(t, new LinearLayout.LayoutParams(-2, -2, 1));
        if (undo) {
            TextView u = new TextView(activity);
            u.setText("Undo");
            u.setTextSize(14);
            u.setTypeface(MobileOverlay.uiFont(activity), Typeface.BOLD);
            u.setTextColor(MobileOverlay.C_TAB_TOPBAR);
            u.setGravity(Gravity.CENTER);
            u.setPadding(dp(activity, 14), 0, dp(activity, 14), 0);
            u.setOnClickListener(v -> {
                hide(true);
                MobileOverlay.sendCommand(activity, "act:pick undo");
            });
            pill.addView(u, new LinearLayout.LayoutParams(-2, dp(activity, 40)));
        }

        // A word in the middle, an Undo in the corner (clear of the view's centre), both at the picture's bottom.
        pill.measure(View.MeasureSpec.makeMeasureSpec(Math.max(1, most), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int w = pill.getMeasuredWidth(), h = pill.getMeasuredHeight();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = undo ? view.right - gap - w : view.centerX() - w / 2;
        lp.topMargin = view.bottom - gap - h;
        root.addView(pill, lp);
        shown = pill;
        pill.setAlpha(0f);
        pill.setTranslationY(dp(activity, 8));
        pill.animate().alpha(1f).translationY(0).setDuration(160).start();
        pill.announceForAccessibility(text);
        MAIN.postDelayed(HIDE, undo ? UNDO_MS : SAY_MS);
    }

    static void hide(boolean fade) {
        MAIN.removeCallbacks(HIDE);
        View v = shown;
        shown = null;
        if (v == null) return;
        if (fade) v.animate().alpha(0f).setDuration(160).withEndAction(() -> remove(v)).start();
        else remove(v);
    }

    private static void remove(View v) {
        v.animate().cancel();
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}

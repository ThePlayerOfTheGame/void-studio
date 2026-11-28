package player.studiodroid.overlay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Team Create's people in the top bar: a stack of round avatars when more than one person is editing (tapped: the
 * list of everyone in the session), from the touch plugin's "people" report (fill.py: "people ID NAME;ID NAME", the
 * local user first). Avatars are each user's Roblox headshot, their initial on a colour until it has loaded.
 */
final class TeamPresence {
    private TeamPresence() {}

    static final class Person {
        final long id;
        final String name;
        Person(long id, String name) { this.id = id; this.name = name; }
    }

    private static final int SHOWN = 3;   // avatars in the stack; more are "+N"
    private static final Map<Long, Bitmap> HEADSHOTS = new ConcurrentHashMap<>();
    private static final Map<Long, Boolean> ASKED = new ConcurrentHashMap<>();

    static void clearCache() {
        HEADSHOTS.clear();
        ASKED.clear();
    }

    static void detach() {
        if (popup != null) {
            try { popup.dismiss(); } catch (Exception ignored) { }
            popup = null;
        }
        stack = null;
    }
    private static final ExecutorService FETCH = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static List<Person> people = new ArrayList<>();
    private static String peopleText = "";
    private static LinearLayout stack;
    private static PopupWindow popup;
    private static boolean dark = true;

    /** "ID NAME;ID NAME" as fill.py reports it (null or empty: nobody, not a Team Create session). */
    static List<Person> parse(String text) {
        List<Person> list = new ArrayList<>();
        if (text == null) return list;
        for (String entry : text.split(";")) {
            int space = entry.indexOf(' ');
            if (space <= 0) continue;
            try {
                list.add(new Person(Long.parseLong(entry.substring(0, space)), entry.substring(space + 1).trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return list;
    }

    /** In a Team Create session (the local user is a Player of the edit DataModel then). */
    static boolean teamCreate() { return !people.isEmpty(); }

    /** The avatar stack for the top bar (hidden until two or more people are in the session). */
    static View build(Context ctx) {
        stack = new LinearLayout(ctx);
        stack.setOrientation(LinearLayout.HORIZONTAL);
        stack.setGravity(Gravity.CENTER_VERTICAL);
        stack.setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0);
        stack.setContentDescription("People editing");
        stack.setOnClickListener(TeamPresence::showList);
        stack.setVisibility(View.GONE);
        peopleText = null;   // drawn again into the new bar
        return stack;
    }

    /** The plugin's report; called on every crop report, so nothing changes unless the people did. */
    static void update(String text, boolean editing, boolean darkTheme) {
        String now = editing && text != null ? text : "";
        if (now.equals(peopleText) && darkTheme == dark) return;
        peopleText = now;
        dark = darkTheme;
        people = parse(now);
        if (stack == null) return;
        redraw(stack.getContext());
        if (popup != null && popup.isShowing()) {
            popup.dismiss();
            if (people.size() > 1) showList(stack);
        }
    }

    private static void redraw(Context ctx) {
        stack.removeAllViews();
        stack.setVisibility(people.size() > 1 ? View.VISIBLE : View.GONE);
        if (people.size() <= 1) return;
        int size = dp(ctx, 24), overlap = dp(ctx, 7);
        for (int i = 0; i < Math.min(SHOWN, people.size()); i++) {
            ImageView face = new ImageView(ctx);
            face.setImageBitmap(avatar(ctx, people.get(i), size));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            if (i > 0) lp.leftMargin = -overlap;
            face.setElevation(SHOWN - i);   // the first one on top
            stack.addView(face, lp);
        }
        if (people.size() > SHOWN) {
            TextView more = new TextView(ctx);
            more.setText("+" + (people.size() - SHOWN));
            more.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            more.setTextColor(dark ? 0xffcccccc : 0xff1b1b1b);
            more.setPadding(dp(ctx, 4), 0, 0, 0);
            stack.addView(more, new LinearLayout.LayoutParams(-2, -2));
        }
        for (Person p : people) fetchHeadshot(p.id);
    }

    /** Everyone in the session, under the stack: avatar, name, "You" for the local user. */
    private static void showList(View anchor) {
        if (people.size() <= 1) return;
        Context ctx = anchor.getContext();
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(ctx, 4), dp(ctx, 6), dp(ctx, 4), dp(ctx, 6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(dark ? 0xff2e2e2e : 0xffffffff);
        bg.setCornerRadius(dp(ctx, 8));
        bg.setStroke(dp(ctx, 1), dark ? 0xff474747 : 0xffd0d0d0);
        TextView title = new TextView(ctx);
        title.setText(people.size() + " editing");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(dark ? 0xff9a9a9a : 0xff6a6a6a);
        title.setPadding(dp(ctx, 10), dp(ctx, 2), dp(ctx, 10), dp(ctx, 6));
        list.addView(title);
        int size = dp(ctx, 32);
        for (int i = 0; i < people.size(); i++) {
            Person p = people.get(i);
            LinearLayout row = new LinearLayout(ctx);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 14), dp(ctx, 5));
            ImageView face = new ImageView(ctx);
            face.setImageBitmap(avatar(ctx, p, size));
            row.addView(face, new LinearLayout.LayoutParams(size, size));
            TextView name = new TextView(ctx);
            name.setText(i == 0 ? p.name + "  (you)" : p.name);
            name.setSingleLine(true);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            name.setTextColor(dark ? 0xffe6e6e6 : 0xff1b1b1b);
            name.setPadding(dp(ctx, 10), 0, 0, 0);
            row.addView(name, new LinearLayout.LayoutParams(-2, -2));
            list.addView(row);
        }
        ScrollView scroll = new ScrollView(ctx);
        scroll.setBackground(bg);
        scroll.addView(list);
        int maxH = ctx.getResources().getDisplayMetrics().heightPixels / 2;
        scroll.measure(View.MeasureSpec.makeMeasureSpec(dp(ctx, 280), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        popup = new PopupWindow(scroll, Math.max(dp(ctx, 180), scroll.getMeasuredWidth()),
                Math.min(maxH, scroll.getMeasuredHeight()), true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(ctx, 8));
        popup.showAsDropDown(anchor, 0, dp(ctx, 2), Gravity.END);
    }

    /** The user's headshot in a circle, or their initial on a colour of their own until it is loaded. */
    private static Bitmap avatar(Context ctx, Person p, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float r = size / 2f;
        Bitmap shot = HEADSHOTS.get(p.id);
        float[] hsv = {(Math.abs(Long.hashCode(p.id * 2654435761L)) % 360), 0.45f, 0.62f};
        paint.setColor(Color.HSVToColor(hsv));
        c.drawCircle(r, r, r, paint);
        if (shot != null) {
            int layer = c.saveLayer(0, 0, size, size, null);
            c.drawCircle(r, r, r, paint);
            Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            img.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            c.drawBitmap(shot, new Rect(0, 0, shot.getWidth(), shot.getHeight()), new RectF(0, 0, size, size), img);
            c.restoreToCount(layer);
        } else {
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(Color.WHITE);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextSize(size * 0.48f);
            text.setTextAlign(Paint.Align.CENTER);
            String initial = p.name.isEmpty() ? "?" : p.name.substring(0, p.name.offsetByCodePoints(0, 1)).toUpperCase();
            c.drawText(initial, r, r - (text.descent() + text.ascent()) / 2, text);
        }
        // A ring in the bar's colour, so overlapping faces stay apart.
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Math.max(2, size / 14f));
        ring.setColor(dark ? 0xff353535 : 0xfff3f3f3);
        c.drawCircle(r, r, r - ring.getStrokeWidth() / 2, ring);
        return out;
    }

    /** Roblox's headshot thumbnail for the user (once per user per app run); the stack redrawn when it arrives. */
    private static void fetchHeadshot(long id) {
        if (HEADSHOTS.containsKey(id) || ASKED.putIfAbsent(id, true) != null) return;
        FETCH.execute(() -> {
            try {
                String json = new String(get("https://thumbnails.roblox.com/v1/users/avatar-headshot?userIds=" + id
                        + "&size=150x150&format=Png&isCircular=false"), "UTF-8");
                org.json.JSONArray data = new org.json.JSONObject(json).optJSONArray("data");
                String url = data != null && data.length() > 0 ? data.getJSONObject(0).optString("imageUrl") : "";
                if (!url.startsWith("https://")) return;
                byte[] png = get(url);
                Bitmap shot = BitmapFactory.decodeByteArray(png, 0, png.length);
                if (shot == null) return;
                HEADSHOTS.put(id, shot);
                MAIN.post(() -> {
                    if (stack != null && people.size() > 1) {
                        redraw(stack.getContext());
                        if (popup != null && popup.isShowing() && stack.isAttachedToWindow()) {
                            popup.dismiss();
                            showList(stack);
                        }
                    }
                });
            } catch (Exception e) {
                ASKED.remove(id);   // tried again with the next change
            }
        });
    }

    private static byte[] get(String address) throws java.io.IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(address).openConnection();
        http.setConnectTimeout(8000);
        http.setReadTimeout(8000);
        try (InputStream in = http.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > 2_000_000) throw new java.io.IOException("too large");
            }
            return out.toByteArray();
        } finally {
            http.disconnect();
        }
    }

    private static int dp(Context ctx, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }
}

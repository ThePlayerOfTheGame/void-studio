package player.studiodroid;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mobile mode's place picker, standing in for Studio's start page: the experiences the signed-in
 * account can edit (its own, each group's, other creators' it opened before), each opening into its
 * places, plus a new place. Looks like the touch layout (WebStudio's dark style). The list comes from
 * scripts/places.py in the rootfs (it reads the account Studio signed in with); the last one is kept and
 * shown at once while a fresh one loads.
 */
public class PlacesActivity extends Activity {
    private static final String TAG = "StudioDroid";
    // WebStudio's palette (Foundation dark tokens)
    private static final int NAV = 0xff121215, PANEL = 0xff191a1f, RAISE = 0xff202227, LINE = 0x1fd0d9fb,
            TEXT = 0xfff7f7f8, TEXT2 = 0xffd5d7dd, DIM = 0xff8a8c95, ACCENT = 0xff335fff, WASH = 0xff1f2a4b;

    /** Prevent the Studio home-page watcher from putting a second picker above this one. */
    static volatile boolean active;

    /** Open the selected place in desktop mode instead of the touch layout. */
    static final String EXTRA_DESKTOP = "desktop";
    private boolean desktop;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService pool;
    /** A load or icon fetch can finish after this screen was left; it must not touch the views or the
     *  shut-down pool then (a rejected task would kill the whole app). */
    private volatile boolean dead;
    /** A cached signed-out result is not authoritative until this launch checks Studio's registry. */
    private volatile boolean fresh;
    private volatile boolean refreshing;
    private float dp;
    private LinearLayout list;
    private ScrollView scroll;
    private View localFilesHeader;
    private TextView subtitle, state;
    private EditText search;
    private JSONObject data;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        active = true;
        desktop = getIntent().getBooleanExtra(EXTRA_DESKTOP, false);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(NAV);
        getWindow().setNavigationBarColor(NAV);
        dp = getResources().getDisplayMetrics().density;
        // Avoid four simultaneous downloads and full-size icon decodes while Studio is starting.
        pool = Executors.newFixedThreadPool(Runtime.lowMemoryDevice(this) ? 1 : 2);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        // top bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(px(18), px(14), px(18), px(12));
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Places", 22, TEXT, true);
        heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView file = text("File", 13, TEXT2, true);
        file.setGravity(Gravity.CENTER);
        file.setBackground(pressable());
        file.setOnClickListener(v -> showFileMenu(v));
        heading.addView(file, new LinearLayout.LayoutParams(px(48), px(40)));
        bar.addView(heading);
        subtitle = text("", 14, DIM, true);
        bar.addView(subtitle);
        root.addView(bar);
        root.addView(line());

        // search
        search = new EditText(this);
        search.setHint("Find an experience");
        search.setHintTextColor(DIM);
        search.setTextColor(TEXT);
        search.setTextSize(16);
        search.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        search.setSingleLine(true);
        search.setBackground(round(NAV, px(8), LINE));
        search.setPadding(px(14), px(10), px(14), px(10));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) { draw(); }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.setMargins(px(12), px(12), px(12), px(4));
        root.addView(search, slp);

        scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(6), px(4), px(6), px(24));
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        state = text("Loading your places…", 15, DIM, true);
        state.setPadding(px(12), px(16), px(12), px(16));
        File cache = cacheFile();
        if (cache.exists()) {
            try {
                data = new JSONObject(new String(Files.readAllBytes(cache.toPath())));
            } catch (IOException | JSONException ignored) {
            }
        }
        // This is often the first result saved before Studio completed login. Do not show a stale
        // sign-out message while the live credential check is still running. If there is no credential
        // at all, the signed-in cache belongs to a previous account and is not worth showing.
        if (data != null && (!data.optBoolean("signedIn") || !MobileOverlay.credentialsPresent(this)))
            data = null;
        fresh = data != null;
        draw();
        load();
    }

    @Override
    public void onBackPressed() {
        if (desktop) {
            startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
            return;
        }
        // Without a place open there is nothing to go back to in mobile mode: back to the app's home.
        Log.i(TAG, "places: back, studio running " + RuntimeService.studioRunning() + ", at home " + MobileOverlay.atHome);
        if (!RuntimeService.studioRunning() || (MobileOverlay.atHome && MobileOverlay.opening == null))
            startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    @Override
    protected void onDestroy() {
        active = false;
        dead = true;
        handler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        super.onDestroy();
    }

    private File cacheFile() {
        return new File(getFilesDir(), "places.json");
    }

    private void load() {
        load(0);
    }

    private void load(int attempt) {
        pool.execute(() -> {
            if (attempt == 0) {
                try {
                    RuntimeService.installAssets(this, Runtime.rootfs(this));   // places.sh may be newer than the rootfs
                } catch (IOException e) {
                    Log.e(TAG, "cannot update the scripts", e);
                }
            }
            String json = run("list");
            handler.post(() -> {
                if (dead)
                    return;
                try {
                    JSONObject fresh = new JSONObject(json);
                    data = fresh;
                    if (fresh.optBoolean("signedIn")) {
                        this.fresh = true;
                        Files.write(cacheFile().toPath(), json.getBytes());
                    } else if (attempt < 4 && MobileOverlay.credentialsPresent(this)) {
                        // Studio may finish login between two reads of user.reg. Retry only while a
                        // credential exists; a genuinely signed-out account should see the sign-in
                        // button on the first result instead of waiting through four retries.
                        handler.postDelayed(() -> load(attempt + 1), 2500);
                        return;
                    } else {
                        this.fresh = true;
                    }
                } catch (JSONException | IOException e) {
                    if (attempt < 4) {
                        handler.postDelayed(() -> load(attempt + 1), 2500);
                        return;
                    }
                    if (data == null) {
                        this.fresh = true;
                        state.setText("Couldn't load your places. Check the connection and try again.");
                    }
                }
                draw();
            });
        });
    }

    /** scripts/places.sh in the rootfs; its JSON output. */
    private String run(String... args) {
        try {
            Process p = Runtime.script(this, false, "places.sh", args).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            p.waitFor();
            return out.toString().trim();
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "places.sh " + String.join(" ", args), e);
            return "";
        }
    }

    private void draw() {
        if (dead)
            return;
        list.removeAllViews();
        localFilesHeader = null;
        list.addView(newPlaceRow());
        if (!fresh) {
            state.setText("Checking your Studio sign-in…");
            list.addView(state);
            return;
        }
        if (data == null) {
            list.addView(state);
            return;
        }
        if (!data.optBoolean("signedIn")) {
            state.setText("Sign in to Roblox to load your experiences. The sign-in page will appear here.");
            list.addView(state);
            Button signIn = new Button(this);
            signIn.setText("Sign in to Roblox");
            signIn.setAllCaps(false);
            signIn.setTextSize(16);
            signIn.setTextColor(TEXT);
            signIn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            signIn.setBackground(round(ACCENT, px(10), 0));
            signIn.setOnClickListener(v -> {
                MobileOverlay.beginSignIn(this);
                startActivity(new Intent(this, com.termux.x11.MainActivity.class));
                finish();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(52));
            lp.setMargins(px(12), px(8), px(12), px(12));
            list.addView(signIn, lp);
            return;
        }
        JSONObject user = data.optJSONObject("user");
        if (user != null)
            subtitle.setText(user.optString("displayName", user.optString("name")) + "  ·  @" + user.optString("name"));
        String q = search.getText().toString().trim().toLowerCase();
        JSONArray sections = data.optJSONArray("sections");
        for (int i = 0; sections != null && i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            JSONArray items = section.optJSONArray("items");
            List<JSONObject> shown = new ArrayList<>();
            for (int k = 0; items != null && k < items.length(); k++) {
                JSONObject item = items.optJSONObject(k);
                if (q.isEmpty() || item.optString("name").toLowerCase().contains(q))
                    shown.add(item);
            }
            if (shown.isEmpty())
                continue;
            String kind = section.optString("kind");
            View sectionHeader = header(section.optString("title"),
                    kind.equals("group") ? "Group" : kind.equals("creator") ? "Created by this player" : null);
            if (kind.equals("files")) localFilesHeader = sectionHeader;
            list.addView(sectionHeader);
            for (JSONObject item : shown)
                list.addView(kind.equals("files") ? fileRow(item) : experienceRow(item));
        }
    }

    // ---------------------------------------------------------------- rows

    private View newPlaceRow() {
        LinearLayout row = row(px(56));
        TextView plus = text("+", 24, TEXT, true);
        plus.setGravity(Gravity.CENTER);
        plus.setBackground(round(ACCENT, px(10), 0));
        row.addView(plus, new LinearLayout.LayoutParams(px(44), px(44)));
        LinearLayout words = words("New place", "A baseplate, on this phone");
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(this::createPlace);
        return row;
    }

    /** Places has no document to save/publish; expose only the applicable File actions. */
    private void showFileMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "New");
        menu.getMenu().add(0, 2, 1, "Open from File");
        menu.getMenu().add(0, 3, 2, "Open from Roblox");
        menu.getMenu().add(0, 4, 3, "On this phone");
        menu.getMenu().add(0, 5, 4, "Refresh places");
        menu.getMenu().add(0, 6, 5, "Desktop mode");
        menu.getMenu().add(0, 7, 6, "Home");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: createPlace(null); break;
                case 2:
                    startActivity(new Intent(this, FilePickerActivity.class)
                            .putExtra(FilePickerActivity.EXTRA_ACTION, "openfile"));
                    break;
                case 3:
                    search.setText("");
                    scroll.smoothScrollTo(0, 0);
                    search.requestFocus();
                    break;
                case 4:
                    search.setText("");
                    scroll.post(() -> {
                        if (localFilesHeader != null)
                            scroll.smoothScrollTo(0, localFilesHeader.getTop());
                        else
                            Toast.makeText(this, "No local places yet", Toast.LENGTH_SHORT).show();
                    });
                    break;
                case 5: load(); break;
                case 6:
                    MobileOverlay.useDesktopMode(this);
                    startForegroundService(new Intent(this, RuntimeService.class)
                            .setAction(RuntimeService.ACTION_STUDIO));
                    startActivity(new Intent(this, com.termux.x11.MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                    finish();
                    break;
                case 7:
                    startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
                    finish();
                    break;
                default: return false;
            }
            return true;
        });
        menu.show();
    }

    private void createPlace(View trigger) {
        if (trigger != null) trigger.setEnabled(false);
        pool.execute(() -> {
            try {
                JSONObject made = new JSONObject(run("new"));
                handler.post(() -> {
                    if (!dead) open(made.optString("file"), made.optString("name"), null, null);
                });
            } catch (JSONException e) {
                handler.post(() -> {
                    if (dead) return;
                    if (trigger != null) trigger.setEnabled(true);
                    Toast.makeText(this, "Couldn't create a place", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private View header(String title, String note) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setPadding(px(12), px(18), px(12), px(6));
        h.addView(text(title, 17, TEXT, true));
        if (note != null)
            h.addView(text(note, 13, DIM, true));
        return h;
    }

    private View experienceRow(JSONObject item) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = row(px(68));
        ImageView icon = new ImageView(this);
        icon.setBackground(round(RAISE, px(10), 0));
        icon.setClipToOutline(true);
        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        row.addView(icon, new LinearLayout.LayoutParams(px(48), px(48)));
        String sub = item.optString("creator");
        String updated = item.optString("updated");
        if (updated.length() >= 10)
            sub += (sub.isEmpty() ? "" : "  ·  ") + "updated " + updated.substring(0, 10);
        row.addView(words(item.optString("name"), sub), new LinearLayout.LayoutParams(0, -2, 1));
        TextView chev = text("›", 26, DIM, false);
        chev.setPadding(px(14), px(8), px(4), px(8));   // its own target: expanding is a separate action
        row.addView(chev);
        box.addView(row);
        LinearLayout places = new LinearLayout(this);
        places.setOrientation(LinearLayout.VERTICAL);
        places.setVisibility(View.GONE);
        box.addView(places);
        loadIcon(icon, item.optString("icon"));

        // Tapping the experience opens its start place at once. The chevron is for experiences that
        // have more than one place: it lists them, and each lists row opens on a tap.
        long universe = item.optLong("id");
        row.setOnClickListener(v -> {
            long root = item.optLong("rootPlaceId");
            if (root > 0)
                open("roblox-studio:1+launchmode:edit+task:EditPlace+placeId:" + root + "+universeId:" + universe,
                        item.optString("name"), item.optString("icon"), item.optString("creator"));
            else   // no root place in the listing: fall back to the place list
                togglePlaces(places, chev, item);
        });
        chev.setOnClickListener(v -> togglePlaces(places, chev, item));
        return box;
    }

    private void togglePlaces(LinearLayout places, TextView chev, JSONObject item) {
        if (places.getVisibility() == View.VISIBLE) {
            places.setVisibility(View.GONE);
            chev.setText("›");
            return;
        }
        chev.setText("⌄");
        places.setVisibility(View.VISIBLE);
        places.removeAllViews();
        places.addView(text("  Loading places…", 14, DIM, true));
        long universe = item.optLong("id");
        pool.execute(() -> {
            JSONArray found = null;
            try {
                found = new JSONObject(run("places", String.valueOf(universe))).optJSONArray("places");
            } catch (JSONException ignored) {
            }
            JSONArray result = found;
            handler.post(() -> {
                places.removeAllViews();
                if (result == null || result.length() == 0) {
                    // Roblox would not list them: the start place is enough to open the experience.
                    places.addView(placeRow(item.optString("name"), item.optLong("rootPlaceId"), universe, true,
                            item.optString("icon"), item.optString("creator")));
                    return;
                }
                for (int k = 0; k < result.length(); k++) {
                    JSONObject p = result.optJSONObject(k);
                    places.addView(placeRow(p.optString("name"), p.optLong("id"), universe,
                            p.optLong("id") == item.optLong("rootPlaceId"),
                            item.optString("icon"), item.optString("creator")));
                }
            });
        });
    }

    private View placeRow(String name, long placeId, long universe, boolean start, String icon, String creator) {
        LinearLayout row = row(px(50));
        row.setPadding(px(64), 0, px(12), 0);
        row.addView(words(name, start ? "Start place" : "Place " + placeId), new LinearLayout.LayoutParams(0, -2, 1));
        TextView open = text("Open", 15, TEXT, true);
        open.setBackground(round(ACCENT, px(16), 0));
        open.setPadding(px(16), px(6), px(16), px(6));
        row.addView(open);
        row.setOnClickListener(v -> open("roblox-studio:1+launchmode:edit+task:EditPlace+placeId:" + placeId
                + "+universeId:" + universe, name, icon, creator));
        return row;
    }

    private View fileRow(JSONObject item) {
        LinearLayout row = row(px(56));
        row.addView(words(item.optString("name"), item.optString("file")), new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> open(item.optString("file"), item.optString("name")));
        return row;
    }

    /** Opens it in Studio (started with it if need be) and goes back to the display, which covers
     *  Studio until the place's 3D view is up. */
    private void open(String target, String name) {
        open(target, name, null, null);
    }

    private void open(String target, String name, String icon, String creator) {
        if (target.endsWith("MIC-DEV.rbxl") && !refreshing) {
            refreshing = true;
            pool.execute(() -> {
                run("refresh");   // latest cloud save, without a Team Create session
                handler.post(() -> {
                    refreshing = false;
                    open(target, name, icon, creator);
                });
            });
            return;
        }
        if (!MobileOverlay.credentialsPresent(this)) {
            // A cached list can outlive a sign-out. Do not wait on a place that Studio cannot open.
            MobileOverlay.beginSignIn(this);
            startActivity(new Intent(this, com.termux.x11.MainActivity.class));
            finish();
            return;
        }
        MobileOverlay.beginPlace();                  // wait for the new place's touch layout
        MobileOverlay.keepAwake(this, 10 * 60_000);   // a big place can take several minutes
        if (desktop)
            MobileOverlay.useDesktopMode(this);       // no cover; Studio's desktop window is the surface
        else {
            MobileOverlay.enabled = true;
            MobileOverlay.opening = name;
            MobileOverlay.placeName = name;
            MobileOverlay.openingIcon = icon;
            MobileOverlay.openingCreator = creator;
        }
        startForegroundService(new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_OPEN)
                .putExtra("target", target));
        startActivity(new Intent(this, com.termux.x11.MainActivity.class).addFlags(
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    // ---------------------------------------------------------------- bits

    private LinearLayout row(int height) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(height);
        row.setPadding(px(12), px(6), px(12), px(6));
        row.setBackground(pressable());
        row.setClickable(true);
        return row;
    }

    private LinearLayout words(String main, String sub) {
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        w.setPadding(px(14), 0, px(8), 0);
        TextView a = text(main, 16.5f, TEXT, true);
        a.setSingleLine(true);
        a.setEllipsize(android.text.TextUtils.TruncateAt.END);
        w.addView(a);
        if (sub != null && !sub.isEmpty()) {
            TextView b = text(sub, 13.5f, DIM, true);
            b.setSingleLine(true);
            b.setEllipsize(android.text.TextUtils.TruncateAt.END);
            w.addView(b);
        }
        return w;
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, px(1) / 2)));
        return v;
    }

    private GradientDrawable round(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0)
            d.setStroke(Math.max(1, px(1)), stroke);
        return d;
    }

    private android.graphics.drawable.Drawable pressable() {
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(WASH, px(6), 0));
        s.addState(new int[] {}, round(Color.TRANSPARENT, px(6), 0));
        return s;
    }

    private void loadIcon(ImageView view, String url) {
        if (url == null || !url.startsWith("https://") || dead)
            return;
        File cached = new File(getCacheDir(), "icon-" + Integer.toHexString(url.hashCode()));
        try {
            pool.execute(() -> {
                try {
                    if (!cached.exists()) {
                        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(15000);
                        File part = new File(cached.getPath() + ".part");
                        try (InputStream in = c.getInputStream();
                             java.io.OutputStream out = Files.newOutputStream(part.toPath())) {
                            byte[] buf = new byte[8192];
                            for (int n; (n = in.read(buf)) > 0; )
                                out.write(buf, 0, n);
                            if (!part.renameTo(cached))
                                part.delete();
                        } finally {
                            c.disconnect();
                        }
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(cached.getPath(), bounds);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    int longest = Math.max(bounds.outWidth, bounds.outHeight);
                    opts.inSampleSize = 1;
                    while (longest > 192 * opts.inSampleSize)
                        opts.inSampleSize <<= 1;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap b = BitmapFactory.decodeFile(cached.getPath(), opts);
                    if (b != null)
                        handler.post(() -> {
                            if (!dead)
                                view.setImageBitmap(b);
                        });
                } catch (IOException ignored) {
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // The screen was closed between the check and the submit.
        }
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

}

package player.studiodroid.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextUtils;
import android.widget.CompoundButton;
import android.widget.ImageView;
import player.studiodroid.ui.AddonIcon;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import player.studiodroid.ui.StudioTheme;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Reusable Community Add-on Manager view used in two places:
 * - {@link AddonsActivity} (opened from Places menu): card-based manager screen.
 * - In-Studio "Add-ons" panel tab ({@link player.studiodroid.overlay.MobileOverlay}): styled 1:1
 *   with Studio's built-in "Plugins" (Plugin Management) tab.
 *
 * Every add-on row supports ON/OFF toggling, a circular reset-to-defaults arrow next to the toggle,
 * and an expandable Options dropdown for per-feature controls (e.g. Moon/Eclipse edge snap).
 */
public class AddonsPanelView extends LinearLayout {
    public static final int REQ_PICK_ADDON = 4101;
    private static final int MAX_PICK_BYTES = 2 * 1024 * 1024;

    public interface Host {
        Activity getActivity();
        void launchFilePicker(Intent intent, int requestCode);
        default void onBackPressed() {}
        default void onOptionsChanged() {}
    }

    private final Host host;
    private final boolean inStudioTab;
    private final float dp;
    private final ExecutorService localIo = Executors.newSingleThreadExecutor();
    private final ExecutorService netIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed = false;

    private int NAV, PANEL, RAISE, LINE, TEXT, TEXT2, DIM, ACCENT, WASH, GREEN, WARN;
    private boolean dark;

    private LinearLayout body;
    private TextView statusBanner;
    private List<AddonStore.AddonEntry> installed = new ArrayList<>();
    private List<AddonStore.RegistryAddon> catalog = new ArrayList<>();
    private final Set<String> expandedOptions = new HashSet<>();
    private boolean checking = false;
    private boolean pendingRecheck = false;
    private int localMutationSeq = 0;
    private String lastError = null;
    private int pendingUpdates = 0;

    public AddonsPanelView(Host host, boolean inStudioTab) {
        super(host.getActivity());
        this.host = host;
        this.inStudioTab = inStudioTab;
        this.dp = getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        applyTheme();
        buildChrome();
        refreshAll(false);
    }

    public void destroy() {
        destroyed = true;
        localIo.shutdownNow();
        netIo.shutdownNow();
    }

    public void retheme() {
        boolean nowDark = StudioTheme.dark(getContext());
        if (nowDark == dark) return;
        applyTheme();
        removeAllViews();
        buildChrome();
        draw();
    }

    private void applyTheme() {
        dark = StudioTheme.dark(getContext());
        if (inStudioTab) {
            // Plugin Management uses Studio's surface and stroke colors, even under the gray ribbon.
            NAV = PANEL = dark ? 0xff191a1f : 0xffffffff;
            RAISE = dark ? 0xff202227 : 0xfff7f7f8;
            LINE = dark ? 0xff353741 : 0xffd5d7dd;
            TEXT = dark ? 0xffeeeeee : 0xff202227;
            TEXT2 = dark ? 0xffbcbec8 : 0xff494d5a;
            DIM = dark ? 0xff85899c : 0xff606575;
            ACCENT = 0xff335fff;
            WASH = dark ? 0xff32343d : 0xffe4e6ec;
            GREEN = 0xff40a651;
            WARN = dark ? 0xffffb02e : 0xffc27800;
        } else {
            NAV = StudioTheme.pick(getContext(), 0xff1f2024, 0xfff2f2f4);
            PANEL = StudioTheme.pick(getContext(), 0xff1f2024, 0xffffffff);
            RAISE = StudioTheme.pick(getContext(), 0xff2b2d33, 0xffeeeff1);
            LINE = StudioTheme.pick(getContext(), 0xff303136, 0xffdcdde1);
            TEXT = StudioTheme.pick(getContext(), 0xffffffff, 0xff202227);
            TEXT2 = StudioTheme.pick(getContext(), 0xffd5d7dd, 0xff494d5a);
            DIM = StudioTheme.pick(getContext(), 0xffa2a4ab, 0xff6a6f81);
            ACCENT = 0xff335fff;
            WASH = StudioTheme.pick(getContext(), 0xff3a3c44, 0xffdfe3f2);
            GREEN = StudioTheme.pick(getContext(), 0xff39c582, 0xff1f9d60);
            WARN = StudioTheme.pick(getContext(), 0xffffb02e, 0xffc27800);
        }
        setBackgroundColor(PANEL);
    }

    private TextView updateAllButton;

    private void buildStudioBar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(px(20), 0, px(22), 0);
        bar.addView(text("Add-ons", 18, TEXT, true), new LayoutParams(0, -2, 1));
        updateAllButton = pillAction("Update all", RAISE, TEXT2);
        updateAllButton.setSingleLine();
        updateAllButton.setEnabled(false);
        updateAllButton.setOnClickListener(v -> updateAll());
        bar.addView(updateAllButton, new LayoutParams(px(98), px(30)));
        TextView add = pillAction("+", ACCENT, Color.WHITE);
        add.setTextSize(19);
        add.setPadding(0, 0, 0, 0);
        add.setContentDescription("Upload or install an add-on");
        add.setOnClickListener(this::showMoreMenu);
        LayoutParams lp = new LayoutParams(px(28), px(28));
        lp.leftMargin = px(22);
        bar.addView(add, lp);
        addView(bar, new LayoutParams(-1, px(70)));
    }

    private void buildPlacesBar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(NAV);
        bar.setPadding(px(4), px(6), px(8), px(6));

        TextView back = text("\u2190", 22, TEXT, false);
        back.setGravity(Gravity.CENTER);
        back.setBackground(pressable());
        back.setContentDescription("Back");
        back.setOnClickListener(v -> host.onBackPressed());
        bar.addView(back, new LayoutParams(px(48), px(48)));

        TextView title = text("Community Add-ons", 19, TEXT, true);
        title.setPadding(px(4), 0, px(8), 0);
        bar.addView(title, new LayoutParams(0, -2, 1));

        TextView refreshBtn = pillAction("Updates", RAISE, TEXT);
        refreshBtn.setOnClickListener(v -> refreshAll(true));
        LayoutParams rlp = new LayoutParams(-2, px(36));
        rlp.rightMargin = px(6);
        bar.addView(refreshBtn, rlp);

        TextView uploadBtn = pillAction("+ Upload", ACCENT, Color.WHITE);
        uploadBtn.setOnClickListener(v -> pickCustomAddonFile());
        LayoutParams ulp = new LayoutParams(-2, px(36));
        ulp.rightMargin = px(4);
        bar.addView(uploadBtn, ulp);

        TextView moreBtn = text("\u22ee", 20, TEXT, true);
        moreBtn.setGravity(Gravity.CENTER);
        moreBtn.setBackground(pressable());
        moreBtn.setContentDescription("More options");
        moreBtn.setOnClickListener(this::showMoreMenu);
        bar.addView(moreBtn, new LayoutParams(px(36), px(36)));

        addView(bar);
        addView(line());
    }

    private void buildChrome() {
        if (inStudioTab) buildStudioBar();
        else buildPlacesBar();
        statusBanner = text("", 12, DIM, false);
        statusBanner.setPadding(px(12), px(6), px(12), px(6));
        statusBanner.setBackgroundColor(RAISE);
        statusBanner.setVisibility(GONE);
        addView(statusBanner);

        ScrollView scroll = new ScrollView(getContext());
        body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        if (inStudioTab) body.setPadding(px(20), 0, px(22), px(28));
        else body.setPadding(px(12), px(6), px(12), px(28));
        scroll.addView(body);
        addView(scroll, new LayoutParams(-1, 0, 1));
    }

    public void handleFileResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_PICK_ADDON || resultCode != Activity.RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        Activity act = host.getActivity();
        if (act == null || !isAlive()) return;
        Uri uri = data.getData();
        String name = queryDisplayName(act, uri);
        runLocal(() -> {
            try (InputStream in = act.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("Could not open selected file");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0, n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_PICK_BYTES) throw new IOException("Add-on exceeds 2 MiB limit");
                    out.write(buf, 0, n);
                }
                AddonStore.AddonEntry added = AddonStore.installCustomFile(act, name, out.toByteArray());
                postUi(() -> {
                    localMutationSeq++;
                    Toast.makeText(act,
                            "Uploaded " + (added != null ? added.name : name),
                            Toast.LENGTH_SHORT).show();
                    host.onOptionsChanged();
                    refreshAll(false);
                });
            } catch (Exception ex) {
                postUi(() -> Toast.makeText(act, "Upload failed: " + ex.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private boolean isAlive() {
        Activity act = host.getActivity();
        return !destroyed && act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private void postUi(Runnable r) {
        if (destroyed) return;
        main.post(() -> {
            if (isAlive()) r.run();
        });
    }

    private void runLocal(Runnable r) {
        if (destroyed || localIo.isShutdown()) return;
        try {
            localIo.execute(r);
        } catch (RejectedExecutionException ignored) {}
    }

    private void runNet(Runnable r) {
        if (destroyed || netIo.isShutdown()) return;
        try {
            netIo.execute(r);
        } catch (RejectedExecutionException ignored) {}
    }

    private void showMoreMenu(View anchor) {
        Activity act = host.getActivity();
        if (act == null) return;
        PopupMenu popup = new PopupMenu(new ContextThemeWrapper(act,
                dark ? android.R.style.Theme_Material : android.R.style.Theme_Material_Light), anchor);
        popup.getMenu().add(0, 1, 0, "Upload .luau / .lua file");
        popup.getMenu().add(0, 2, 1, "Install add-on from URL");
        popup.getMenu().add(0, 3, 2, "Check for updates");
        popup.getMenu().add(0, 4, 3, "Set community registry URL");
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: pickCustomAddonFile(); return true;
                case 2: showInstallUrlDialog(); return true;
                case 3: refreshAll(true); return true;
                case 4: showRegistryUrlDialog(); return true;
                default: return false;
            }
        });
        popup.show();
    }

    public void refreshAll(boolean toastResult) {
        Activity act = host.getActivity();
        if (act == null || !isAlive()) return;
        runLocal(() -> {
            List<AddonStore.AddonEntry> local = AddonStore.listInstalled(act);
            postUi(() -> {
                installed = local;
                draw();
            });
        });

        if (checking) {
            pendingRecheck = true;
            return;
        }
        checking = true;
        pendingRecheck = false;
        lastError = null;
        final int seqAtStart = localMutationSeq;
        setStatus(inStudioTab ? null : "Checking community registry and updates\u2026");
        runNet(() -> {
            List<AddonStore.RegistryAddon> remote = new ArrayList<>();
            String err = null;
            try {
                remote = AddonStore.fetchRegistry(act);
            } catch (IOException e) {
                err = e.getMessage();
            }
            // Re-read current local state after network fetch; if local state mutates during checkUpdates,
            // merge update flags onto live entries on the UI thread instead of restoring a stale snapshot.
            List<AddonStore.AddonEntry> local = AddonStore.listInstalled(act);
            int updates = AddonStore.checkUpdates(act, local, remote);
            final List<AddonStore.RegistryAddon> finalRemote = remote;
            final String finalErr = err;
            postUi(() -> {
                checking = false;
                boolean stale = (localMutationSeq != seqAtStart);
                if (!stale) {
                    installed = local;
                    pendingUpdates = updates;
                } else {
                    java.util.Map<String, AddonStore.AddonEntry> checkedByFile = new java.util.HashMap<>();
                    for (AddonStore.AddonEntry e : local) {
                        checkedByFile.put(e.pluginFilename.toLowerCase(Locale.ROOT), e);
                    }
                    int mergedUpdates = 0;
                    for (AddonStore.AddonEntry cur : installed) {
                        AddonStore.AddonEntry match = checkedByFile.get(cur.pluginFilename.toLowerCase(Locale.ROOT));
                        if (match != null && match.enabled == cur.enabled
                                && java.util.Objects.equals(match.sha256, cur.sha256)) {
                            cur.updateAvailable = match.updateAvailable;
                            cur.latestVersion = match.latestVersion;
                            cur.updateUrl = match.updateUrl;
                            cur.updateSha256 = match.updateSha256;
                            cur.updateRemote = match.updateRemote;
                        }
                        if (cur.updateAvailable) mergedUpdates++;
                    }
                    pendingUpdates = mergedUpdates;
                }
                catalog = finalRemote;
                lastError = finalErr;
                int shownUpdates = pendingUpdates;
                if (inStudioTab) {
                    setStatus(null);
                } else if (shownUpdates > 0) {
                    setStatus(shownUpdates + (shownUpdates == 1 ? " add-on update available" : " add-on updates available"));
                } else if (finalErr != null) {
                    setStatus("Offline or registry unavailable (" + finalErr + ")");
                } else {
                    setStatus(null);
                }
                draw();
                if (toastResult) {
                    String msg = shownUpdates > 0
                            ? shownUpdates + " update" + (shownUpdates == 1 ? "" : "s") + " available"
                            : (finalErr != null ? "Could not reach registry" : "All add-ons are up to date");
                    Toast.makeText(act, msg, Toast.LENGTH_SHORT).show();
                }
                if (stale || pendingRecheck) {
                    pendingRecheck = false;
                    refreshAll(false);
                }
            });
        });
    }

    private void setStatus(String msg) {
        if (msg == null || msg.isEmpty()) {
            statusBanner.setVisibility(GONE);
        } else {
            statusBanner.setText(msg);
            statusBanner.setVisibility(VISIBLE);
        }
    }

    private void draw() {
        body.removeAllViews();

        if (inStudioTab) {
            updateAllButton.setEnabled(!checking && pendingUpdates > 0);
        } else if (pendingUpdates > 0) {
            LinearLayout banner = card(WASH);
            banner.setOrientation(HORIZONTAL);
            banner.setGravity(Gravity.CENTER_VERTICAL);
            TextView msg = text(pendingUpdates + (pendingUpdates == 1 ? " update ready" : " updates ready"),
                    14, TEXT, true);
            banner.addView(msg, new LayoutParams(0, -2, 1));
            TextView btn = pillAction("Update All", ACCENT, Color.WHITE);
            btn.setOnClickListener(v -> updateAll());
            banner.addView(btn, new LayoutParams(-2, px(32)));
            LayoutParams lp = new LayoutParams(-1, -2);
            lp.bottomMargin = px(8);
            body.addView(banner, lp);
        }

        if (!inStudioTab) {
            TextView note = text(
                    "Toggling an add-on immediately syncs Studio's Plugins folder.",
                    12.5f, DIM, false);
            note.setPadding(px(2), px(2), px(2), px(10));
            body.addView(note);
        }

        if (inStudioTab && pendingUpdates > 0) {
            addSectionHeader("Pending updates");
            for (AddonStore.AddonEntry e : installed)
                if (e.updateAvailable) body.addView(buildInstalledCard(e), cardMargin());
        }
        if (!inStudioTab || installed.size() > pendingUpdates)
            addSectionHeader(inStudioTab ? "Installed" : "Installed Add-ons (" + installed.size() + ")");
        for (AddonStore.AddonEntry e : installed) {
            if (!inStudioTab || !e.updateAvailable) body.addView(buildInstalledCard(e), cardMargin());
        }

        Set<String> installedIds = new HashSet<>();
        Set<String> installedFiles = new HashSet<>();
        for (AddonStore.AddonEntry e : installed) {
            installedIds.add(e.id.toLowerCase(Locale.ROOT));
            installedFiles.add(e.pluginFilename.toLowerCase(Locale.ROOT));
        }
        List<AddonStore.RegistryAddon> available = new ArrayList<>();
        for (AddonStore.RegistryAddon r : catalog) {
            String pfn = (r.filename.endsWith(".luau")
                    ? r.filename.substring(0, r.filename.length() - 5) + ".lua"
                    : r.filename).toLowerCase(Locale.ROOT);
            if (!installedIds.contains(r.id.toLowerCase(Locale.ROOT)) && !installedFiles.contains(pfn)) {
                available.add(r);
            }
        }

        if (inStudioTab && available.isEmpty() && !checking && lastError == null) return;
        addSectionHeader("Community Registry");
        if (inStudioTab && available.isEmpty()) {
            TextView retry = text(checking ? "Checking for updates…" : "Registry unavailable. Tap to retry.", 14, TEXT2, false);
            retry.setOnClickListener(v -> refreshAll(true));
            body.addView(retry);
            return;
        }
        if (available.isEmpty()) {
            LinearLayout empty = card(RAISE);
            String emptyText = lastError != null
                    ? "Could not load the community registry right now. You can still toggle installed add-ons, adjust feature options, upload a local .luau/.lua file, or install from an HTTPS URL."
                    : (catalog.isEmpty()
                    ? "No community add-ons published to the registry yet. Tap + Upload to import a local .luau/.lua add-on or use \u22ee \u2192 Install from URL."
                    : "All community registry add-ons are already installed.");
            empty.addView(text(emptyText, 13, TEXT2, false));
            body.addView(empty, cardMargin());
        } else {
            for (AddonStore.RegistryAddon r : available) {
                body.addView(buildCatalogCard(r), cardMargin());
            }
        }
    }

    // Plugin Management uses a 40 x 24 track with a dark thumb in both states.
    private final class StudioSwitch extends CompoundButton {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        StudioSwitch() {
            super(AddonsPanelView.this.getContext(), null, 0);
            setButtonDrawable(null);
            setBackground(null);
            setClickable(true);
            setFocusable(true);
        }

        @Override public CharSequence getAccessibilityClassName() {
            return Switch.class.getName();
        }

        @Override protected void onDraw(Canvas canvas) {
            float y = getHeight() / 2f;
            paint.setColor(isChecked() ? GREEN : (dark ? 0xff525252 : 0xffbcbec8));
            canvas.drawRoundRect(0, y - px(12), getWidth(), y + px(12), px(12), px(12), paint);
            paint.setColor(dark ? 0xff2e2e2e : Color.WHITE);
            canvas.drawCircle(isChecked() ? getWidth() - px(12) : px(12), y, px(10), paint);
        }
    }

    private boolean compact;

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (inStudioTab && compact != (w < px(520))) {
            compact = w < px(520);
            post(this::draw);
        }
    }

    // Keep the thumbnail and separator aligned with the Plugins list. On narrow panels
    // put the trailing controls below the text so they never squeeze out the name.
    private View studioRow(AddonStore.AddonEntry entry, AddonStore.RegistryAddon remote) {
        boolean local = entry != null;
        String name = local ? entry.name : remote.name;
        String author = local ? entry.author : remote.author;
        String description = local ? entry.description : remote.description;
        String version = local ? entry.version : remote.version;
        String devices = AddonStore.formFactorLabel(local ? entry.formFactors : remote.formFactors);

        LinearLayout row = new LinearLayout(getContext());
        int inset = px(compact ? 54 : 92);
        ImageView icon = new ImageView(getContext());
        int side = px(compact ? 40 : 60);
        icon.setImageBitmap(AddonIcon.bitmap(getContext(), side, dark));
        icon.setBackgroundColor(RAISE);
        LayoutParams iconLp = new LayoutParams(side, side);
        iconLp.leftMargin = px(3);
        iconLp.rightMargin = inset - side - iconLp.leftMargin;
        iconLp.topMargin = px(28);
        row.addView(icon, iconLp);

        LinearLayout content = new LinearLayout(getContext());
        content.setOrientation(VERTICAL);
        row.addView(content, new LayoutParams(0, -2, 1));
        LinearLayout mainRow = new LinearLayout(getContext());
        mainRow.setOrientation(compact ? VERTICAL : HORIZONTAL);
        mainRow.setGravity(Gravity.CENTER_VERTICAL);
        mainRow.setMinimumHeight(px(155));
        mainRow.setPadding(0, px(22), 0, px(16));
        content.addView(mainRow);
        LinearLayout info = new LinearLayout(getContext());
        info.setOrientation(VERTICAL);
        mainRow.addView(info, compact ? new LayoutParams(-1, -2) : new LayoutParams(0, -2, 1));
        TextView title = text(name, 16, TEXT, false);
        info.addView(title);
        if (author != null && !author.isEmpty())
            info.addView(text(author, 13, dark ? 0xff6084c7 : 0xff335fff, false));
        if (description != null && !description.isEmpty()) {
            TextView desc = text(description, 13, TEXT2, false);
            if (local) {
                if (!compact) desc.setMinLines(2);
                desc.setMaxLines(2);
                desc.setEllipsize(TextUtils.TruncateAt.END);
            }
            info.addView(desc);
        }
        TextView meta = text("v" + version + "   |   " + devices, 12, DIM, false);
        meta.setPadding(0, px(3), 0, 0);
        info.addView(meta);
        LinearLayout actions = new LinearLayout(getContext());
        actions.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        mainRow.addView(actions, new LayoutParams(compact ? -1 : -2, -2));
        if (local) {
            info.setOnClickListener(v -> showAddonDetails(entry));
            if (entry.updateAvailable) {
                LayoutParams lp = new LayoutParams(-2, px(30));
                lp.rightMargin = px(12);
                actions.addView(updateButton(entry), lp);
            }
            addControls(entry, actions);
            TextView details = pillAction("⋯", RAISE, TEXT2);
            details.setPadding(0, 0, 0, 0);
            details.setTextSize(17);
            details.setContentDescription("Details for " + name);
            details.setOnClickListener(v -> showAddonDetails(entry));
            LayoutParams lp = new LayoutParams(px(30), px(30));
            lp.leftMargin = px(compact ? 12 : 30);
            actions.addView(details, lp);
            addOptions(entry, info, content);
        } else {
            actions.addView(installButton(remote), new LayoutParams(px(98), px(30)));
        }
        content.addView(line());
        return row;
    }

    private void addControls(AddonStore.AddonEntry entry, LinearLayout top) {
        Activity act = host.getActivity();
        // Circular reset-to-defaults arrow button right next to the toggle switch.
        if (entry.optionDefs != null && !entry.optionDefs.isEmpty()) {
            boolean modified = AddonStore.hasCustomOptions(entry);
            TextView resetBtn = circularResetButton(modified);
            resetBtn.setContentDescription("Reset " + entry.name + " to defaults");
            resetBtn.setOnClickListener(v -> {
                if (act == null) return;
                runLocal(() -> {
                    try {
                        AddonStore.resetAddonOptions(act, entry);
                        postUi(() -> {
                            localMutationSeq++;
                            Toast.makeText(act, entry.name + " reset to defaults", Toast.LENGTH_SHORT).show();
                            host.onOptionsChanged();
                            draw();
                        });
                    } catch (IOException ex) {
                        postUi(() -> Toast.makeText(act, "Reset failed: " + ex.getMessage(), Toast.LENGTH_LONG).show());
                    }
                });
            });
            LayoutParams resetLp = new LayoutParams(px(30), px(30));
            resetLp.rightMargin = px(8);
            top.addView(resetBtn, resetLp);
        }

        CompoundButton sw = inStudioTab ? new StudioSwitch() : new Switch(getContext());
        sw.setContentDescription(entry.name);
        sw.setChecked(entry.enabled);
        final boolean[] reverting = {false};
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (reverting[0] || act == null) return;
            buttonView.setEnabled(false);
            runLocal(() -> {
                try {
                    AddonStore.setEnabled(act, entry, isChecked);
                    postUi(() -> {
                        localMutationSeq++;
                        buttonView.setEnabled(true);
                        Toast.makeText(act,
                                entry.name + (isChecked ? " enabled" : " disabled"),
                                Toast.LENGTH_SHORT).show();
                        host.onOptionsChanged();
                    });
                } catch (IOException ex) {
                    postUi(() -> {
                        reverting[0] = true;
                        try {
                            buttonView.setChecked(!isChecked);
                        } finally {
                            reverting[0] = false;
                        }
                        buttonView.setEnabled(true);
                        Toast.makeText(act, "Failed: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                    });
                }
            });
        });
        if (inStudioTab) top.addView(sw, new LayoutParams(px(40), px(44)));
        else top.addView(sw);
    }

    private View buildInstalledCard(AddonStore.AddonEntry entry) {
        if (inStudioTab) return studioRow(entry, null);
        LinearLayout card = card(RAISE);
        card.setOrientation(VERTICAL);

        LinearLayout top = new LinearLayout(getContext());
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout info = new LinearLayout(getContext());
        info.setOrientation(VERTICAL);
        info.addView(text(entry.name, 15, TEXT, true));

        LinearLayout badges = new LinearLayout(getContext());
        badges.setOrientation(HORIZONTAL);
        badges.setPadding(0, px(3), 0, 0);
        badges.addView(badge("v" + entry.version, WASH, TEXT2));
        badges.addView(badge(AddonStore.formFactorLabel(entry.formFactors), WASH, TEXT2));
        badges.addView(badge(entry.builtin ? "Built-in" : (entry.custom ? "Custom" : "Community"),
                entry.builtin ? WASH : ACCENT, entry.builtin ? DIM : Color.WHITE));
        if (entry.updateAvailable) {
            badges.addView(badge("Update" + (entry.latestVersion != null ? " v" + entry.latestVersion : ""),
                    WARN, Color.BLACK));
        }
        info.addView(badges);
        top.addView(info, new LayoutParams(0, -2, 1));

        addControls(entry, top);
        card.addView(top);

        if (entry.description != null && !entry.description.isEmpty()) {
            TextView desc = text(entry.description, 12.5f, TEXT2, false);
            desc.setPadding(0, px(5), 0, 0);
            card.addView(desc);
        }

        addOptions(entry, card, card);
        if (entry.updateAvailable) {
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.END);
            row.setPadding(0, px(8), 0, 0);
            row.addView(updateButton(entry), new LayoutParams(-2, px(30)));
            card.addView(row);
        }
        info.setOnClickListener(v -> showAddonDetails(entry));
        return card;
    }

    private TextView updateButton(AddonStore.AddonEntry entry) {
        TextView upd = pillAction(inStudioTab ? "Update" : "Update Now",
                inStudioTab ? RAISE : ACCENT, inStudioTab ? TEXT2 : Color.WHITE);
        upd.setOnClickListener(v -> updateSingle(entry));
        return upd;
    }

    private void addOptions(AddonStore.AddonEntry entry, LinearLayout headerParent, LinearLayout optionsParent) {
        if (entry.optionDefs != null && !entry.optionDefs.isEmpty()) {
            boolean isExpanded = expandedOptions.contains(entry.id);
            LinearLayout optHeader = new LinearLayout(getContext());
            optHeader.setOrientation(HORIZONTAL);
            optHeader.setGravity(Gravity.CENTER_VERTICAL);
            if (!inStudioTab) optHeader.setPadding(0, px(8), 0, px(2));
            String arrow = isExpanded ? "\u25b4 " : "\u25be ";
            TextView optToggle = text(arrow + "Options (" + entry.optionDefs.size() + ")",
                    12, inStudioTab ? TEXT2 : ACCENT, !inStudioTab);
            optHeader.addView(optToggle, new LayoutParams(0, -2, 1));
            optHeader.setOnClickListener(v -> {
                if (expandedOptions.contains(entry.id)) expandedOptions.remove(entry.id);
                else expandedOptions.add(entry.id);
                draw();
            });
            if (inStudioTab) optHeader.setMinimumHeight(px(24));
            headerParent.addView(optHeader);

            if (isExpanded) {
                LinearLayout optBox = new LinearLayout(getContext());
                optBox.setOrientation(VERTICAL);
                optBox.setPadding(px(10), px(8), px(10), px(6));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(PANEL);
                bg.setCornerRadius(px(8));
                bg.setStroke(px(1), LINE);
                optBox.setBackground(bg);
                LayoutParams boxLp = new LayoutParams(-1, -2);
                boxLp.topMargin = px(4);

                for (int i = 0; i < entry.optionDefs.size(); i++) {
                    AddonStore.OptionDef opt = entry.optionDefs.get(i);
                    optBox.addView(buildOptionRow(entry, opt));
                    if (i + 1 < entry.optionDefs.size()) {
                        View sep = line();
                        LayoutParams slp = new LayoutParams(-1, Math.max(1, px(1)));
                        slp.topMargin = px(6);
                        slp.bottomMargin = px(6);
                        optBox.addView(sep, slp);
                    }
                }
                if (inStudioTab) boxLp.bottomMargin = px(15);
                optionsParent.addView(optBox, boxLp);
            }
        }
    }

    private View buildOptionRow(AddonStore.AddonEntry entry, AddonStore.OptionDef opt) {
        Activity act = host.getActivity();
        boolean toggle = opt.isOnOff();
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(!toggle && compact ? VERTICAL : HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = new LinearLayout(getContext());
        left.setOrientation(VERTICAL);
        left.addView(text(opt.label, 12.5f, TEXT, true));
        if (opt.description != null && !opt.description.isEmpty()) {
            left.addView(text(opt.description, 11, DIM, false));
        }
        row.addView(left, !toggle && compact ? new LayoutParams(-1, -2) : new LayoutParams(0, -2, 1));

        String currentVal = entry.optionValues.get(opt.key);
        if (currentVal == null) currentVal = opt.defaultValue;
        if (toggle) {
            CompoundButton sw = inStudioTab ? new StudioSwitch() : new Switch(getContext());
            sw.setContentDescription(opt.label);
            sw.setChecked("on".equals(currentVal));
            final boolean[] reverting = {false};
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (reverting[0] || act == null) return;
                String picked = isChecked ? "on" : "off";
                buttonView.setEnabled(false);
                runLocal(() -> {
                    try {
                        AddonStore.setAddonOption(act, entry, opt.key, picked);
                        postUi(() -> {
                            localMutationSeq++;
                            buttonView.setEnabled(true);
                            host.onOptionsChanged();
                            draw();
                        });
                    } catch (IOException ex) {
                        postUi(() -> {
                            reverting[0] = true;
                            try {
                                buttonView.setChecked(!isChecked);
                            } finally {
                                reverting[0] = false;
                            }
                            buttonView.setEnabled(true);
                            Toast.makeText(act, "Save failed: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                        });
                    }
                });
            });
            LayoutParams slp = inStudioTab ? new LayoutParams(px(40), px(44)) : new LayoutParams(-2, -2);
            slp.leftMargin = px(12);
            row.addView(sw, slp);
            return row;
        }
        TextView dropdown = new TextView(getContext());
        dropdown.setText(opt.labelFor(currentVal) + " \u25be");
        dropdown.setTextSize(11.5f);
        dropdown.setTextColor(TEXT);
        dropdown.setPadding(px(10), px(6), px(10), px(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(RAISE);
        bg.setCornerRadius(px(6));
        bg.setStroke(px(1), LINE);
        dropdown.setBackground(bg);
        dropdown.setOnClickListener(v -> {
            if (act == null) return;
            PopupMenu menu = new PopupMenu(new ContextThemeWrapper(act,
                    dark ? android.R.style.Theme_Material : android.R.style.Theme_Material_Light), v);
            for (int i = 0; i < opt.values.length; i++) {
                menu.getMenu().add(0, i, i, opt.labels[i]);
            }
            menu.setOnMenuItemClickListener(item -> {
                int idx = item.getItemId();
                if (idx < 0 || idx >= opt.values.length) return false;
                String picked = opt.values[idx];
                runLocal(() -> {
                    try {
                        AddonStore.setAddonOption(act, entry, opt.key, picked);
                        postUi(() -> {
                            localMutationSeq++;
                            host.onOptionsChanged();
                            draw();
                        });
                    } catch (IOException ex) {
                        postUi(() -> Toast.makeText(act, "Save failed: " + ex.getMessage(), Toast.LENGTH_LONG).show());
                    }
                });
                return true;
            });
            menu.show();
        });
        LayoutParams dlp = new LayoutParams(-2, -2);
        if (compact) dlp.topMargin = px(6);
        else dlp.leftMargin = px(8);
        row.addView(dropdown, dlp);
        return row;
    }

    private TextView circularResetButton(boolean highlighted) {
        TextView tv = text("\u21ba", 15, highlighted ? Color.WHITE : TEXT2, true);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(highlighted ? ACCENT : WASH);
        circle.setStroke(px(1), LINE);
        tv.setBackground(circle);
        tv.setAlpha(highlighted ? 1f : 0.78f);
        return tv;
    }

    private View buildCatalogCard(AddonStore.RegistryAddon item) {
        if (inStudioTab) return studioRow(null, item);
        LinearLayout card = card(RAISE);
        card.setOrientation(VERTICAL);

        LinearLayout top = new LinearLayout(getContext());
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout info = new LinearLayout(getContext());
        info.setOrientation(VERTICAL);
        info.addView(text(item.name, 15, TEXT, true));

        LinearLayout badges = new LinearLayout(getContext());
        badges.setOrientation(HORIZONTAL);
        badges.setPadding(0, px(3), 0, 0);
        badges.addView(badge("v" + item.version, WASH, TEXT2));
        badges.addView(badge(AddonStore.formFactorLabel(item.formFactors), WASH, TEXT2));
        if (!item.author.isEmpty()) badges.addView(badge(item.author, WASH, DIM));
        info.addView(badges);

        top.addView(info, new LayoutParams(0, -2, 1));

        TextView installBtn = installButton(item);
        top.addView(installBtn, new LayoutParams(-2, px(32)));
        card.addView(top);

        if (!item.description.isEmpty()) {
            TextView desc = text(item.description, 12.5f, TEXT2, false);
            desc.setPadding(0, px(5), 0, 0);
            card.addView(desc);
        }
        return card;
    }

    private TextView installButton(AddonStore.RegistryAddon item) {
        Activity act = host.getActivity();
        TextView installBtn = pillAction("Install", GREEN, Color.WHITE);
        installBtn.setOnClickListener(v -> {
            if (act == null) return;
            installBtn.setEnabled(false);
            installBtn.setText("Installing\u2026");
            runNet(() -> {
                try {
                    AddonStore.installFromUrl(act, item.url, item.filename, item);
                    postUi(() -> {
                        localMutationSeq++;
                        Toast.makeText(act, "Installed " + item.name, Toast.LENGTH_SHORT).show();
                        host.onOptionsChanged();
                        refreshAll(false);
                    });
                } catch (IOException ex) {
                    postUi(() -> {
                        installBtn.setEnabled(true);
                        installBtn.setText("Install");
                        Toast.makeText(act, "Install failed: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                    });
                }
            });
        });
        return installBtn;
    }

    private void showAddonDetails(AddonStore.AddonEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("Version: ").append(entry.version).append('\n');
        sb.append("Author: ").append(entry.author).append('\n');
        sb.append("Form factor: ").append(AddonStore.formFactorLabel(entry.formFactors)).append('\n');
        sb.append("Plugin file: ").append(entry.pluginFilename).append('\n');
        sb.append("Status: ").append(entry.enabled ? "Enabled" : "Disabled");
        if (entry.sourceUrl != null && !entry.sourceUrl.isEmpty()) {
            sb.append("\nSource: ").append(entry.sourceUrl);
        }
        if (entry.description != null && !entry.description.isEmpty()) {
            sb.append("\n\n").append(entry.description);
        }

        AlertDialog.Builder b = dialog()
                .setTitle(entry.name)
                .setMessage(sb.toString())
                .setPositiveButton("Close", null)
                .setNeutralButton("View Source", (d, w) -> showSourceDialog(entry));
        if (!entry.builtin) {
            b.setNegativeButton("Remove", (d, w) -> confirmRemove(entry));
        }
        b.show();
    }

    private void showSourceDialog(AddonStore.AddonEntry entry) {
        Activity act = host.getActivity();
        if (act == null) return;
        runLocal(() -> {
            String src;
            try {
                src = AddonStore.readSourceText(act, entry);
            } catch (IOException e) {
                src = "Could not read source: " + e.getMessage();
            }
            if (src.length() > 16000) {
                src = src.substring(0, 16000) + "\n\n-- [truncated preview]";
            }
            final String preview = src;
            postUi(() -> {
                ScrollView sv = new ScrollView(act);
                TextView tv = text(preview, 11, TEXT2, false);
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextIsSelectable(true);
                tv.setPadding(px(14), px(10), px(14), px(10));
                sv.addView(tv);
                dialog().setTitle(entry.pluginFilename)
                        .setView(sv)
                        .setPositiveButton("Close", null)
                        .show();
            });
        });
    }

    private void confirmRemove(AddonStore.AddonEntry entry) {
        Activity act = host.getActivity();
        if (act == null) return;
        dialog().setTitle("Remove " + entry.name + "?")
                .setMessage("This deletes the add-on from Void/Addons and removes it from Studio's Plugins folder.")
                .setPositiveButton("Remove", (d, w) -> runLocal(() -> {
                    try {
                        AddonStore.removeAddon(act, entry);
                        postUi(() -> {
                            localMutationSeq++;
                            Toast.makeText(act, "Removed " + entry.name, Toast.LENGTH_SHORT).show();
                            host.onOptionsChanged();
                            refreshAll(false);
                        });
                    } catch (IOException ex) {
                        postUi(() -> Toast.makeText(act, "Remove failed: " + ex.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void updateSingle(AddonStore.AddonEntry entry) {
        Activity act = host.getActivity();
        if (act == null) return;
        setStatus("Updating " + entry.name + "\u2026");
        runNet(() -> {
            AddonStore.RegistryAddon remote = findRemote(entry);
            try {
                AddonStore.updateAddon(act, entry, remote);
                postUi(() -> {
                    localMutationSeq++;
                    Toast.makeText(act, "Updated " + entry.name, Toast.LENGTH_SHORT).show();
                    host.onOptionsChanged();
                    refreshAll(false);
                });
            } catch (IOException ex) {
                postUi(() -> {
                    setStatus(null);
                    Toast.makeText(act, "Update failed: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void updateAll() {
        Activity act = host.getActivity();
        if (act == null) return;
        setStatus("Updating add-ons\u2026");
        final List<AddonStore.AddonEntry> snapshot = new ArrayList<>(installed);
        runNet(() -> {
            int ok = 0, fail = 0;
            for (AddonStore.AddonEntry e : snapshot) {
                if (!e.updateAvailable) continue;
                try {
                    AddonStore.updateAddon(act, e, findRemote(e));
                    ok++;
                } catch (IOException ex) {
                    fail++;
                }
            }
            final int fOk = ok, fFail = fail;
            postUi(() -> {
                localMutationSeq++;
                Toast.makeText(act,
                        "Updated " + fOk + " add-on" + (fOk == 1 ? "" : "s")
                                + (fFail > 0 ? " (" + fFail + " failed)" : ""),
                        Toast.LENGTH_SHORT).show();
                host.onOptionsChanged();
                refreshAll(false);
            });
        });
    }

    private AddonStore.RegistryAddon findRemote(AddonStore.AddonEntry entry) {
        for (AddonStore.RegistryAddon r : catalog) {
            if (r.id.equalsIgnoreCase(entry.id)) return r;
        }
        return null;
    }

    private void pickCustomAddonFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            host.launchFilePicker(intent, REQ_PICK_ADDON);
        } catch (Exception e) {
            Activity act = host.getActivity();
            if (act != null) Toast.makeText(act, "No file picker available", Toast.LENGTH_SHORT).show();
        }
    }

    private static String queryDisplayName(Activity act, Uri uri) {
        try (Cursor c = act.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {}
        String path = uri.getLastPathSegment();
        if (path != null) {
            int slash = path.lastIndexOf('/');
            return slash >= 0 ? path.substring(slash + 1) : path;
        }
        return "CustomAddon.luau";
    }

    private void showInstallUrlDialog() {
        Activity act = host.getActivity();
        if (act == null) return;
        EditText input = new EditText(act);
        input.setHint("https://raw.githubusercontent.com/.../MyAddon.luau");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setTextColor(TEXT);
        input.setHintTextColor(DIM);
        int pad = px(16);
        LinearLayout wrap = new LinearLayout(act);
        wrap.setPadding(pad, px(8), pad, 0);
        wrap.addView(input, new LayoutParams(-1, -2));

        dialog().setTitle("Install Add-on from URL")
                .setMessage("Enter a direct HTTPS link to a .luau or .lua Void Studio add-on. Updates can be checked automatically from this URL.")
                .setView(wrap)
                .setPositiveButton("Install", (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (url.isEmpty()) return;
                    setStatus("Downloading add-on\u2026");
                    runNet(() -> {
                        try {
                            AddonStore.AddonEntry added = AddonStore.installFromUrl(act, url, null, null);
                            postUi(() -> {
                                localMutationSeq++;
                                Toast.makeText(act,
                                        "Installed " + (added != null ? added.name : "add-on"),
                                        Toast.LENGTH_SHORT).show();
                                host.onOptionsChanged();
                                refreshAll(false);
                            });
                        } catch (IOException ex) {
                            postUi(() -> {
                                setStatus(null);
                                Toast.makeText(act, "Install failed: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                            });
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showRegistryUrlDialog() {
        Activity act = host.getActivity();
        if (act == null) return;
        EditText input = new EditText(act);
        input.setText(AddonStore.getRegistryUrl(act));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setTextColor(TEXT);
        int pad = px(16);
        LinearLayout wrap = new LinearLayout(act);
        wrap.setPadding(pad, px(8), pad, 0);
        wrap.addView(input, new LayoutParams(-1, -2));

        dialog().setTitle("Community Registry URL")
                .setView(wrap)
                .setPositiveButton("Save", (d, w) -> runLocal(() -> {
                    try {
                        AddonStore.setRegistryUrl(act, input.getText().toString().trim());
                        postUi(() -> refreshAll(true));
                    } catch (IOException ex) {
                        postUi(() -> Toast.makeText(act, "Save failed: " + ex.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }))
                .setNeutralButton("Reset Default", (d, w) -> runLocal(() -> {
                    try {
                        AddonStore.setRegistryUrl(act, AddonStore.DEFAULT_REGISTRY_URL);
                        postUi(() -> refreshAll(true));
                    } catch (IOException ignored) {}
                }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addSectionHeader(String label) {
        if (inStudioTab) {
            TextView section = text(label, 15, TEXT2, false);
            section.setGravity(Gravity.BOTTOM);
            body.addView(section, new LayoutParams(-1, px(32)));
            return;
        }
        TextView h = text(label.toUpperCase(Locale.ROOT), 11, DIM, true);
        h.setPadding(px(4), px(8), px(4), px(5));
        body.addView(h);
    }

    private LinearLayout card(int bg) {
        LinearLayout ll = new LinearLayout(getContext());
        ll.setOrientation(VERTICAL);
        ll.setPadding(px(14), px(12),
                px(14), px(12));
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(px(10));
        d.setStroke(px(1), LINE);
        ll.setBackground(d);
        return ll;
    }

    private LayoutParams cardMargin() {
        LayoutParams lp = new LayoutParams(-1, -2);
        if (!inStudioTab) lp.bottomMargin = px(8);
        return lp;
    }

    private TextView badge(String label, int bg, int fg) {
        TextView tv = text(label, 10, fg, true);
        tv.setPadding(px(6), px(2), px(6), px(2));
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(px(5));
        tv.setBackground(d);
        LayoutParams lp = new LayoutParams(-2, -2);
        lp.rightMargin = px(5);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView pillAction(String label, int bg, int fg) {
        TextView tv = text(label, 12.5f, fg, !inStudioTab);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(px(10), 0, px(10), 0);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(px(inStudioTab ? 3 : 8));
        if (inStudioTab && bg == RAISE) d.setStroke(px(1), LINE);
        tv.setBackground(d);
        return tv;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(getContext());
        tv.setText(s);
        tv.setTextSize(sp);
        if (inStudioTab) tv.setIncludeFontPadding(false);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private View line() {
        View v = new View(getContext());
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LayoutParams(-1, Math.max(1, px(1))));
        return v;
    }

    private GradientDrawable pressable() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.TRANSPARENT);
        d.setCornerRadius(px(8));
        return d;
    }

    private AlertDialog.Builder dialog() {
        Activity act = host.getActivity();
        return new AlertDialog.Builder(new ContextThemeWrapper(act,
                dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert));
    }

    private int px(int v) {
        return Math.round(v * dp);
    }
}

package player.studiodroid.settings;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.FileObserver;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import player.studiodroid.R;
import player.studiodroid.runtime.XServerService;

/** AI Assistants, all in one: one chat for every model of every installed assistant. Their terminals and the list to
 *  install from are behind its menu. */
final class AiAssistantHubView extends LinearLayout {
    /** What was open last, for the next time the tab or the screen is made. */
    private static AiAssistantCatalog.Assistant last;
    private static boolean lastTerminal;
    /** To do with the next one made, once it is on screen. */
    static java.util.function.Consumer<AiAssistantHubView> next;
    /** The chat another model was picked from: picked again with nothing said in between, it is as it was. */
    private static AiChat left;

    private final Activity activity;
    private final Runnable back;
    /** Null: from Home, where Roblox's own assistant can't be. */
    private final AiAssistantViews.Studio studio;
    private final AiUi ui;
    private final FrameLayout top;
    private AiBar bar;
    private final FrameLayout body;
    private AiModelPicker picker;
    private AiHistoryView history;
    private AiLocalModels local;
    private AiAccountsView accounts;
    /** Null: the list. */
    private AiAssistantCatalog.Assistant open;
    private boolean terminal, queued;
    private FileObserver links;
    private final Runnable jobs = this::installsChanged, chats = this::chatChanged;
    private final ViewTreeObserver.OnGlobalLayoutListener layout = () -> AiUi.aboveKeyboard(this, true);

    /** BACK null: as a tab in Studio, which has the close button. */
    AiAssistantHubView(Activity activity, Runnable back, AiAssistantViews.Studio studio) {
        super(activity);
        this.activity = activity;
        this.back = back;
        this.studio = studio;
        ui = new AiUi(activity);
        setOrientation(VERTICAL);
        setBackgroundColor(ui.panel);
        setClickable(true);   // (touches never reach Studio's picture under it)
        top = new FrameLayout(activity);
        addView(top, new LayoutParams(-1, -2));
        body = new FrameLayout(activity);
        addView(body, new LayoutParams(-1, 0, 1));
        if (!showChat()) showList();
    }

    @Override
    protected void onMeasure(int w, int h) {
        if (body.getChildAt(0) instanceof AiChatView)   // (the list has no header here)
            top.setVisibility(getPaddingBottom() > 0 && ui.tight(MeasureSpec.getSize(h) - getPaddingBottom()) ? GONE : VISIBLE);
        super.onMeasure(w, h);
    }

    /** The one used last, or any; null: none is installed. */
    static AiAssistantCatalog.Assistant lastUsed(Activity activity) {
        AiAssistantCatalog.Assistant a = last != null ? last
                : AiAssistantCatalog.byId(AiChat.prefs(activity).getString("last", ""));
        if (a != null && AiAssistantCatalog.isInstalled(activity, a)) return a;
        for (AiAssistantCatalog.Assistant b : AiAssistantCatalog.ALL) if (AiAssistantCatalog.isInstalled(activity, b)) return b;
        return null;
    }

    /** False: none is installed. */
    boolean showChat() {
        AiAssistantCatalog.Assistant a = lastUsed(activity);
        if (a == null) return false;
        show(a, lastTerminal && a == last);
        return true;
    }

    /** What the next one made shows. */
    static void opensWith(AiAssistantCatalog.Assistant a) {
        if (a != last) lastTerminal = false;
        last = a;
    }

    void showList() {
        closePicker(null);
        open = null;
        top.setVisibility(GONE);   // (the list has its own)
        boolean any = false;
        for (AiAssistantCatalog.Assistant a : AiAssistantCatalog.ALL) any |= AiAssistantCatalog.isInstalled(activity, a);
        put(new AiAssistantsPanelView(activity, a -> AiChat.makeRoom(activity, a, () -> show(a, false)), any ? () -> {
            if (!showChat()) showList();
        } : studio != null ? studio::openRoblox : back, () -> {
            show(AiLocalModels.assistant(), false);
            localModels();
        }));
    }

    void show(AiAssistantCatalog.Assistant a, boolean inTerminal) {
        closePicker(AiChat.of(activity, a));
        last = open = a;
        AiChat.prefs(activity).edit().putString("last", a.id).apply();
        // Voice mode goes along: its button is the assistant one is with.
        String voice = AiChat.prefs(activity).getString("voice", "");
        if (!voice.isEmpty() && !voice.equals(a.id)) {
            AiChat.prefs(activity).edit().putString("voice", a.id).apply();
            if (studio != null) studio.voiceChanged();
        }
        lastTerminal = terminal = inTerminal;
        drawBar();
        put(inTerminal ? new AiAssistantTerminalView(activity, a, false, () -> {
            if (open == a && terminal && isAttachedToWindow()) {
                if (AiAssistantCatalog.isInstalled(activity, a)) show(a, false);
                else showList();
            }
        }) : new AiChatView(activity, a, () -> show(a, true), () -> signIn(a), this::openPicker,
                this::accounts));
    }

    /** The assistant's own sign-in, on a terminal until it is done; then the chat again. */
    private void signIn(AiAssistantCatalog.Assistant a) {
        closePicker(null);
        terminal = true;
        drawBar();
        put(new AiAssistantTerminalView(activity, a, true, () -> {
            AiChat c = AiChat.of(activity, a);
            c.stop();   // (its process still is who it was)
            AiAccounts.signedIn(activity, a);
            if (open == a && terminal && isAttachedToWindow()) show(a, false);
            else c.start();
        }));
    }

    private void put(View v) {
        closeHistory();
        closeLocal();
        closeAccounts();
        body.removeAllViews();
        body.addView(v, new FrameLayout.LayoutParams(-1, -1));
    }

    /** True: handled here. */
    boolean goBack() {
        if (picker != null || history != null || local != null || accounts != null) {
            closeAccounts();
            closePicker(null);
            closeHistory();
            closeLocal();
            return true;
        }
        if (open == null) return showChat();
        if (!terminal) return false;
        show(open, false);
        return true;
    }

    // ---------------------------------------------------------------- the model
    private void openPicker() {
        if (picker != null || open == null) return;
        closeHistory();
        closeLocal();
        closeAccounts();
        if (body.getChildAt(0) instanceof AiChatView) AiUi.hideKeyboard(this);
        AiChat here = AiChat.of(activity, open);
        picker = new AiModelPicker(activity, here, studio, new AiModelPicker.Host() {
            @Override
            public void picked(AiAssistantCatalog.Assistant a, String value) {
                pick(here, a, value);
            }

            @Override
            public void roblox() {
                closePicker(null);
                studio.openRoblox();
            }

            @Override
            public void addAssistants() {
                showList();
            }

            @Override
            public void localModels() {
                if (open != AiLocalModels.assistant() || terminal) show(AiLocalModels.assistant(), false);
                AiAssistantHubView.this.localModels();
            }

            @Override
            public void close() {
                closePicker(null);
            }
        });
        body.addView(picker, new FrameLayout.LayoutParams(-1, -1));
    }

    private void closePicker(AiChat kept) {
        if (picker == null) return;
        AiModelPicker p = picker;
        picker = null;
        if (p.hasFocus()) AiUi.hideKeyboard(p);
        body.removeView(p);
        p.done(kept);
    }

    /** A model server of the user's own, for the assistant that is open. */
    void localModels() {
        if (local != null || open == null || !AiLocalModels.takes(open)) return;
        closePicker(AiChat.of(activity, open));
        closeHistory();
        closeAccounts();
        AiUi.hideKeyboard(this);
        local = new AiLocalModels(activity, AiChat.of(activity, open), this::closeLocal);
        body.addView(local, new FrameLayout.LayoutParams(-1, -1));
    }

    private void closeLocal() {
        if (local == null) return;
        if (local.hasFocus()) AiUi.hideKeyboard(local);
        body.removeView(local);
        local = null;
    }

    // ---------------------------------------------------------------- the accounts
    void accounts() {
        if (accounts != null || open == null) return;
        closePicker(AiChat.of(activity, open));
        closeHistory();
        closeLocal();
        AiUi.hideKeyboard(this);
        accounts = new AiAccountsView(activity, open, new AiAccountsView.Host() {
            @Override
            public void use(AiAssistantCatalog.Assistant a, AiAccounts.Account to) {
                if (terminal && a == open) show(a, false);
                else if (a == open) closeAccounts();
                AiChat.of(activity, a).changeAccount(false, why -> Toast.makeText(activity, why != null ? why
                        : a.chatName + " now uses " + to.title(), Toast.LENGTH_LONG).show(), "switch", a.binary, to.id);
            }

            @Override
            public void add(AiAssistantCatalog.Assistant a) {
                AiChat.makeRoom(activity, a, () -> {
                    show(a, false);
                    AiChat.of(activity, a).changeAccount(false, why -> {
                        if (why != null) Toast.makeText(activity, why, Toast.LENGTH_LONG).show();
                        else if (AiAccounts.inTerminal(a) && open == a && isAttachedToWindow()) show(a, true);
                    }, "park", a.binary);
                });
            }

            @Override
            public void signIn(AiAssistantCatalog.Assistant a) {
                AiChat.makeRoom(activity, a, () -> {
                    if (AiAccounts.inTerminal(a)) {
                        show(a, true);
                        return;
                    }
                    if (open != a) show(a, false);
                    if (AiAssistantCatalog.signInHow(a) != null || a.id.equals("claude")) AiAssistantHubView.this.signIn(a);
                    else add(a);   // (it asks for it in the chat, once nobody is signed in)
                });
            }

            @Override
            public void close() {
                closeAccounts();
            }
        });
        body.addView(accounts, new FrameLayout.LayoutParams(-1, -1));
    }

    private void closeAccounts() {
        if (accounts == null) return;
        body.removeView(accounts);
        accounts = null;
    }

    private void pick(AiChat here, AiAssistantCatalog.Assistant a, String value) {
        AiChat.makeRoom(activity, a, () -> picked(here, a, value));
    }

    private void picked(AiChat here, AiAssistantCatalog.Assistant a, String value) {
        AiChat to = AiChat.of(activity, a);
        if (value != null && !value.equals(to.modelNow())) to.pickModel(value);
        if (to == here) {
            closePicker(to);
            return;
        }
        // Another assistant can't go on with this chat: a new one, and this one is among the earlier chats.
        if (to != left && !to.items.isEmpty() && to.canLeave()) to.newSession();
        if (!here.items.isEmpty()) left = here;
        else if (to == left) left = null;
        show(a, false);
    }

    // ---------------------------------------------------------------- the bar
    private void drawBar() {
        AiAssistantCatalog.Assistant a = open;
        top.setVisibility(VISIBLE);
        top.removeAllViews();
        bar = new AiBar(activity, studio, terminal, back == null ? null : () -> {
            if (!goBack()) back.run();
        }, null, new AiBar.Host() {
            @Override
            public void swap() {
                show(a, !terminal);
            }

            @Override
            public void newChat() {
                AiAssistantHubView.this.newChat();
            }

            @Override
            public void earlier() {
                AiAssistantHubView.this.earlier();
            }

            @Override
            public void options(View at) {
                AiAssistantHubView.this.options(at);
            }
        });
        bar.show("", AiBar.picture(activity, ui, a), a);
        drawTitle();
        top.addView(bar, new FrameLayout.LayoutParams(-1, ui.px(AiBar.HEIGHT_DP)));
    }

    void newChat() {
        if (open == null) return;
        if (terminal) show(open, false);
        AiChat c = AiChat.of(activity, open);
        left = null;
        closePicker(null);
        closeHistory();
        closeLocal();
        closeAccounts();
        c.cancel();
        // (Nothing was said in it yet: it is new.)
        if (c.state != AiChat.State.STARTING && !(c.state == AiChat.State.READY && c.items.isEmpty())) c.newSession();
    }

    private void drawTitle() {
        if (open == null) return;
        String s = terminal ? open.name : AiChat.of(activity, open).name();
        if (s.isEmpty()) s = "New chat";
        bar.show(s);
    }

    private void chatChanged() {
        if (queued) return;
        queued = true;
        postDelayed(() -> {
            queued = false;
            drawTitle();
            if (picker != null) picker.draw(false);
        }, 80);
    }

    private void options(View anchor) {
        AiAssistantCatalog.Assistant a = open;
        AiChat chat = AiChat.of(activity, a);
        AiMenu menu = new AiMenu(activity);
        AiBar.voice(menu, activity, studio, a);
        AiAccounts.Account now = AiAccounts.current(a);
        menu.choice(R.drawable.ic_ai_accounts, "Accounts", now == null ? "" : now.title(), false, this::accounts);
        menu.add(R.drawable.ic_ai_new, "Add or remove assistants", this::showList);
        if (!terminal && AiLocalModels.takes(a)) menu.add(R.drawable.ic_ai_server, AiLocalModels.label(activity), this::localModels);
        boolean running = terminal ? AiAssistantSessions.running(a) : AiChat.running(a);
        if (running || chat.hasKey()) menu.line();
        if (chat.hasKey()) menu.add(R.drawable.ic_ai_key, "Forget " + a.maker + " API key", () -> {
            chat.saveKey("");
            chat.stop();
            chat.start();
        });
        if (running) menu.add(R.drawable.ic_ai_stop, "Stop " + a.name, () -> {
            if (terminal) {
                AiAssistantSessions.stop(a);
                show(a, false);
            } else {
                chat.stop();
            }
        });
        menu.show(anchor);
    }

    // ---------------------------------------------------------------- earlier chats, of all assistants
    void earlier() {
        if (open == null) return;
        if (history != null) {
            closeHistory();
            return;
        }
        closePicker(null);
        closeLocal();
        closeAccounts();
        AiUi.hideKeyboard(this);
        history = new AiHistoryView(activity, AiChat.of(activity, open), e -> {
            AiChat.makeRoom(activity, e.assistant, () -> {
                closeHistory();
                left = null;
                AiChat.of(activity, e.assistant).open(e.id);
                if (e.assistant != open || terminal) show(e.assistant, false);
            });
        }, this::closeHistory);
        body.addView(history, new FrameLayout.LayoutParams(-1, -1));
    }

    private void closeHistory() {
        if (history == null) return;
        if (history.hasFocus()) AiUi.hideKeyboard(history);
        body.removeView(history);
        history = null;
    }

    /** Removed while it is on screen here (from the list on another screen). */
    private void installsChanged() {
        if (open != null && !AiAssistantCatalog.isInstalled(activity, open) && !showChat()) showList();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        AiAssistantJobs.listen(jobs);
        AiChat.LISTENERS.add(chats);
        java.util.function.Consumer<AiAssistantHubView> then = next;
        next = null;
        if (then != null) post(() -> then.accept(this));
        chatChanged();
        getViewTreeObserver().addOnGlobalLayoutListener(layout);
        // Sign-in pages: xdg-open leaves its links here. RuntimeService opens and deletes them, but only runs with
        // Studio: one that is still there shortly after is this screen's to open.
        File dir = new File(XServerService.tmpDir(activity), "studio-droid-open");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        links = new FileObserver(dir.getAbsolutePath(), FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String name) {
                if (name != null && name.endsWith(".url")) postDelayed(() -> openLink(new File(dir, name)), 700);
            }
        };
        links.startWatching();
    }

    @Override
    protected void onDetachedFromWindow() {
        links.stopWatching();
        AiAssistantJobs.unlisten(jobs);
        AiChat.LISTENERS.remove(chats);
        closePicker(null);
        getViewTreeObserver().removeOnGlobalLayoutListener(layout);
        super.onDetachedFromWindow();
    }

    private void openLink(File f) {
        try {
            if (!f.exists()) return;
            String url = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            openUrl(activity, url);
        } catch (Exception e) {
            Log.e("StudioDroid", "assistant link", e);
        }
    }

    static void openUrl(Activity activity, String url) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(activity, "No browser is installed to open this link.", Toast.LENGTH_LONG).show();
        }
    }
}

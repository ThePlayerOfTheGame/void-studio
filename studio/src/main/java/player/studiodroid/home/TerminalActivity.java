package player.studiodroid.home;

import player.studiodroid.places.FilePickerActivity;
import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioTheme;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.io.OutputStream;

/**
 * A minimal terminal into the Void Linux userland (PRoot). Lets the user run shell commands
 * inside the same rootfs Studio uses, without a full terminal emulator library.
 */
public class TerminalActivity extends Activity {
    private static final int BG = 0xff0b110e, TEXT = 0xffe8efe9, PROMPT = 0xff478061, INPUT_BG = 0xff141c17;
    private static final int BG_LIGHT = 0xffedf2ee, TEXT_LIGHT = 0xff15201a, PROMPT_LIGHT = 0xff2f5c43, INPUT_BG_LIGHT = 0xffffffff;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile Process process;
    private volatile OutputStream stdin;
    private TextView output;
    private ScrollView scroll;
    private EditText input;
    /** The shell's start and every write to it: never on the UI thread (PRoot's start, a full pipe). In order. */
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** Output is shown at most this often: a command printing fast re-laid out up to 80 KB per 4 KB read. */
    private static final long SHOW_MS = 50;
    private boolean showPending;
    private final Runnable show = () -> {
        showPending = false;
        if (output == null) return;
        output.setText(this.buffer);   // (this.: declared below)
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    };
    private boolean dark;
    private final SpannableStringBuilder buffer = new SpannableStringBuilder();
    private static final int MAX_CHARS = 80_000;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        dark = StudioTheme.dark(this);
        int bg = dark ? BG : BG_LIGHT;
        int text = dark ? TEXT : TEXT_LIGHT;
        int prompt = dark ? PROMPT : PROMPT_LIGHT;
        int inputBg = dark ? INPUT_BG : INPUT_BG_LIGHT;
        StudioTheme.systemBars(this, bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(dark ? 0xff141c17 : 0xffd3ddd5);
        header.setPadding(dp(16), dp(8), dp(8), dp(8));
        TextView title = new TextView(this);
        title.setText("Void Linux Terminal");
        title.setTextColor(text);
        title.setTextSize(16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(text);
        close.setTextSize(20);
        close.setPadding(dp(12), dp(4), dp(12), dp(4));
        close.setOnClickListener(v -> finish());
        header.addView(close);
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Output area
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        output = new TextView(this);
        output.setTextColor(text);
        output.setTextSize(12);
        output.setTypeface(Typeface.MONOSPACE);
        output.setPadding(dp(8), dp(8), dp(8), dp(8));
        output.setTextIsSelectable(true);
        // Tap the output area to show keyboard (for when input is focused but keyboard dismissed)
        output.setOnClickListener(v -> {
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, 0);
        });
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // Input line
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setBackgroundColor(inputBg);
        inputRow.setPadding(dp(8), dp(4), dp(8), dp(4));
        TextView promptView = new TextView(this);
        promptView.setText("$ ");
        promptView.setTextColor(prompt);
        promptView.setTextSize(14);
        promptView.setTypeface(Typeface.MONOSPACE);
        inputRow.addView(promptView);
        input = new EditText(this);
        input.setTextColor(text);
        input.setHintTextColor(dark ? 0xff587060 : 0xff8aaa95);
        input.setHint("command");
        input.setTextSize(14);
        input.setTypeface(Typeface.MONOSPACE);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                sendLine();
                return true;
            }
            return false;
        });
        // Also handle hardware Enter
        input.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN) {
                sendLine();
                return true;
            }
            return false;
        });
        inputRow.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        TextView send = new TextView(this);
        send.setText("▶");
        send.setTextColor(prompt);
        send.setTextSize(20);
        send.setPadding(dp(12), dp(4), dp(4), dp(4));
        send.setOnClickListener(v -> sendLine());
        inputRow.addView(send);
        root.addView(inputRow, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        io.execute(this::startShell);
        input.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (dark != StudioTheme.dark(this))
            recreate();
    }

    private void sendLine() {
        if (stdin == null) return;
        String line = input.getText().toString();
        input.setText("");
        appendOutput("$ " + line + "\n");
        io.execute(() -> {
            OutputStream out = stdin;
            if (out == null) return;
            try {
                out.write((line + "\n").getBytes());
                out.flush();
            } catch (IOException e) {
                handler.post(() -> appendOutput("[terminal: write failed]\n"));
            }
        });
    }

    /** On the io thread. */
    private void startShell() {
        File rootfs = Runtime.rootfs(this);
        if (!rootfs.isDirectory()) {
            handler.post(() -> appendOutput("[terminal: Void Linux is not installed yet — run setup first]\n"));
            return;
        }
        try {
            // Build a PRoot command from any existing script, then replace the script with
            // an interactive bash: we want PRoot's mounts and env vars, just a shell instead.
            // The scripts this build ships (env.sh, fastfetch.jsonc), when a new APK is newer than the rootfs's copy.
            player.studiodroid.runtime.RuntimeService.installAssets(getApplicationContext(), rootfs);
            ProcessBuilder pb = Runtime.script(this, false, "setup.sh");
            java.util.List<String> cmd = pb.command();
            int bashIdx = -1;
            for (int i = cmd.size() - 1; i >= 0; i--) {
                if (cmd.get(i).equals("/bin/bash")) { bashIdx = i; break; }
            }
            if (bashIdx >= 0) {
                // A plain bash reading commands from the pipe: no tty, so -i only printed job-control warnings and
                // echoed each command a second time next to the app's own "$ command" line.
                while (cmd.size() > bashIdx + 1) cmd.remove(cmd.size() - 1);
                cmd.add("--noprofile");
                cmd.add("--norc");
                cmd.add("-s");
            }
            pb.redirectErrorStream(true);
            if (isDestroyed()) return;
            Process p = pb.start();
            process = p;
            OutputStream out = p.getOutputStream();
            // The scripts' environment (Wine, DXVK, FEX, display), from the home directory.
            out.write("source /opt/studio-droid/scripts/env.sh 2>/dev/null; cd /root\n".getBytes());
            // fastfetch greets every session. Installs set up before it was in setup.sh's packages get it here once
            // (Void's xbps, the same repository setup configured); offline, the terminal just opens without it.
            out.write(("if ! command -v fastfetch >/dev/null 2>&1; then echo '[installing fastfetch]';"
                    + " CONNECTION_TIMEOUT=15000 xbps-install -Sy fastfetch >/dev/null 2>&1"
                    + " && rm -f /var/cache/xbps/*.xbps /var/cache/xbps/*.sig*; fi\n"
                    // `fastfetch` as a shell function, so typing it gives the same as the greeting. Plain, it uses
                    // scripts/fastfetch.jsonc: colours on although stdout is a pipe (the output view reads SGR), small
                    // logo, short lines; the 777 OSC marks a hanging indent, so a line that still wraps continues under
                    // the info column, not under the logo (void_small is 11 columns, plus 4 of padding). With options
                    // the user's own choice runs, colours still on (a pipe turns them off).
                    + "fastfetch() { if [ $# -eq 0 ]; then printf '\\033]777;indent;15\\007';"
                    + " command fastfetch -c /opt/studio-droid/scripts/fastfetch.jsonc;"
                    + " printf '\\033]777;indent;0\\007'; else command fastfetch --pipe false \"$@\"; fi; }\n"
                    + "command -v fastfetch >/dev/null 2>&1 && fastfetch 2>/dev/null\n").getBytes());
            out.flush();
            stdin = out;
            readOutput(p.getInputStream());
            if (isDestroyed()) p.destroy();
        } catch (IOException e) {
            handler.post(() -> appendOutput("[terminal: failed to start shell: " + e.getMessage() + "]\n"));
        }
    }

    private void readOutput(InputStream stream) {
        new Thread(() -> {
            // A Reader: a UTF-8 character split between two reads was shown as two broken ones.
            char[] buf = new char[4096];
            StringBuilder lineBuf = new StringBuilder();
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                int n;
                while ((n = reader.read(buf)) >= 0) {
                    final String text = new String(buf, 0, n);
                    handler.post(() -> appendAnsi(text));
                    scanExportLines(lineBuf, text);
                }
            } catch (IOException ignored) {
            }
            handler.post(() -> appendOutput("\n[session ended]\n"));
        }, "terminal-reader").start();
    }

    private final java.util.Set<String> requestedExports = new java.util.HashSet<>();

    /** Triggers Android's Save picker when a script (e.g. ./debug-void-studio.sh) prints "[void-studio] export: /tmp/...". */
    private void scanExportLines(StringBuilder lineBuf, String chunk) {
        lineBuf.append(chunk);
        int nl;
        while ((nl = lineBuf.indexOf("\n")) >= 0) {
            String line = lineBuf.substring(0, nl).replace("\r", "").trim();
            lineBuf.delete(0, nl + 1);
            final String prefix = "[void-studio] export: ";
            if (line.startsWith(prefix)) {
                String path = line.substring(prefix.length()).trim();
                java.io.File report = FilePickerActivity.checkedExport(this, path, true);
                if (report != null && Math.abs(System.currentTimeMillis() - report.lastModified()) < 60_000
                        && requestedExports.add(path)) {
                    handler.post(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            startActivity(new android.content.Intent(this, FilePickerActivity.class)
                                    .putExtra(FilePickerActivity.EXTRA_ACTION, "export")
                                    .putExtra(FilePickerActivity.EXTRA_FILE, path)
                                    .putExtra(FilePickerActivity.EXTRA_RETURN_ONLY, true));
                        }
                    });
                }
            }
        }
        if (lineBuf.length() > 1024)
            lineBuf.delete(0, lineBuf.length() - 256);
    }

    private void appendOutput(String text) {
        buffer.append(text);
        shown();
    }

    // ---- ANSI: SGR colours (16, 256, truecolor), bold; other CSI and OSC sequences are dropped. On the UI thread.
    /** The start of an escape sequence cut off at the end of a read: finished by the next one. */
    private String carry = "";
    private Integer fg, bg;
    private boolean bold;
    /** Hanging indent in columns (OSC 777;indent;N) and where in the buffer it began; -1 = none. */
    private int indentCols, indentStart = -1;

    private void appendAnsi(String chunk) {
        String s = carry + chunk;
        carry = "";
        StringBuilder plain = new StringBuilder();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c != 27) {
                if (c != '\r') plain.append(c);
                i++;
                continue;
            }
            if (i + 1 >= n) { carry = s.substring(i); break; }
            char k = s.charAt(i + 1);
            if (k == '[') {
                int j = i + 2;
                while (j < n && (s.charAt(j) < 0x40 || s.charAt(j) > 0x7e)) j++;
                if (j >= n) {
                    if (n - i < 64) { carry = s.substring(i); break; }
                    i += 2;
                    continue;
                }
                flushPlain(plain);
                char fin = s.charAt(j);
                String params = s.substring(i + 2, j);
                // Erase display, all of it (2) or with the scrollback (3): `clear` sends ESC[H ESC[2J ESC[3J.
                // (ESC[H, cursor home, has nothing to do here: there is no cursor, output only appends.)
                if (fin == 'm') sgr(params);
                else if (fin == 'J' && ("2".equals(params) || "3".equals(params))) clearScreen();
                i = j + 1;
            } else if (k == ']') {
                int end = -1, next = -1;
                for (int j = i + 2; j < n; j++) {
                    char d = s.charAt(j);
                    if (d == 7) { end = j; next = j + 1; break; }
                    if (d == 27 && j + 1 < n && s.charAt(j + 1) == '\\') { end = j; next = j + 2; break; }
                }
                if (end < 0) {
                    if (n - i < 256) { carry = s.substring(i); break; }
                    i += 2;
                    continue;
                }
                flushPlain(plain);
                osc(s.substring(i + 2, end));
                i = next;
            } else if (k == '(' || k == ')' || k == '*' || k == '+') {
                if (i + 2 >= n) { carry = s.substring(i); break; }
                i += 3;   // 3-byte charset designation (e.g. ESC ( B)
            } else {
                i += 2;   // (a two-character escape: nothing to show)
            }
        }
        flushPlain(plain);
        shown();
    }

    /** The whole output gone, as `clear` asks (Ctrl+L / ESC[2J): the text and its colour and indent spans. */
    private void clearScreen() {
        buffer.clear();
        buffer.clearSpans();
        if (indentStart >= 0) indentStart = 0;
    }

    private void flushPlain(StringBuilder plain) {
        if (plain.length() == 0) return;
        int start = buffer.length();
        buffer.append(plain);
        int end = buffer.length();
        plain.setLength(0);
        if (fg != null) buffer.setSpan(new ForegroundColorSpan(fg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bg != null) buffer.setSpan(new BackgroundColorSpan(bg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) buffer.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void osc(String body) {
        if (!body.startsWith("777;indent;")) return;
        int cols;
        try { cols = Integer.parseInt(body.substring(11).trim()); } catch (NumberFormatException e) { return; }
        endIndent();
        if (cols > 0) {
            indentCols = cols;
            indentStart = buffer.length();
        }
    }

    /** The lines since the indent began: wrapped parts start at the indent column. */
    private void endIndent() {
        if (indentStart < 0) return;
        int start = Math.max(0, Math.min(indentStart, buffer.length()));
        int px = Math.round(output.getPaint().measureText("0") * indentCols);
        if (buffer.length() > start)
            buffer.setSpan(new LeadingMarginSpan.Standard(0, px), start, buffer.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        indentStart = -1;
    }

    private void sgr(String params) {
        String[] p = params.isEmpty() ? new String[] {"0"} : params.split(";", -1);
        for (int i = 0; i < p.length; i++) {
            int v;
            try { v = p[i].isEmpty() ? 0 : Integer.parseInt(p[i]); } catch (NumberFormatException e) { continue; }
            if (v == 0) { fg = null; bg = null; bold = false; }
            else if (v == 1) bold = true;
            else if (v == 22) bold = false;
            else if (v >= 30 && v <= 37) fg = ansi(v - 30, true);
            else if (v >= 90 && v <= 97) fg = ansi(v - 90 + 8, true);
            else if (v == 39) fg = null;
            else if (v >= 40 && v <= 47) bg = ansi(v - 40, false);
            else if (v >= 100 && v <= 107) bg = ansi(v - 100 + 8, false);
            else if (v == 49) bg = null;
            else if ((v == 38 || v == 48) && i + 1 < p.length) {
                Integer color = null;
                try {
                    if ("5".equals(p[i + 1]) && i + 2 < p.length) {
                        color = xterm256(Integer.parseInt(p[i + 2]), v == 38);
                        i += 2;
                    } else if ("2".equals(p[i + 1]) && i + 4 < p.length) {
                        color = Color.rgb(Integer.parseInt(p[i + 2]) & 255, Integer.parseInt(p[i + 3]) & 255,
                                Integer.parseInt(p[i + 4]) & 255);
                        i += 4;
                    }
                } catch (NumberFormatException ignored) {
                }
                if (v == 38) fg = color; else bg = color;
            }
        }
    }

    /** The 16 base colours, readable on the theme's background (text: white and black swap in light theme). */
    private Integer ansi(int index, boolean text) {
        int[] night = {0xff2e3436, 0xffe0565b, 0xff5fbf73, 0xffd9b85c, 0xff5c9ae6, 0xffb67ee0, 0xff4fc1c9, 0xffd3d7cf,
                0xff6c7570, 0xffff7b7f, 0xff86e39a, 0xfff2d479, 0xff82b6ff, 0xffd29cfa, 0xff7ae0e6, 0xffffffff};
        int[] light = {0xff1e2420, 0xffc0392b, 0xff2e8540, 0xff9a7400, 0xff2563c4, 0xff8a3fbf, 0xff17808a, 0xff5c6660,
                0xff4a524d, 0xffd6453a, 0xff3a9a50, 0xffae8600, 0xff3473d9, 0xff9b51d0, 0xff1b939e, 0xff1e2420};
        // (Backgrounds keep the real colours: the colours module's blocks show the palette.)
        return text && !this.dark ? light[index] : night[index];
    }

    private Integer xterm256(int n, boolean text) {
        if (n < 16) return ansi(n, text);
        if (n < 232) {
            n -= 16;
            int[] lv = {0, 95, 135, 175, 215, 255};
            return Color.rgb(lv[n / 36], lv[n / 6 % 6], lv[n % 6]);
        }
        int g = 8 + (Math.min(n, 255) - 232) * 10;
        return Color.rgb(g, g, g);
    }

    private void shown() {
        // Trim old output to avoid OOM
        if (buffer.length() > MAX_CHARS) {
            int cut = buffer.length() - MAX_CHARS;
            buffer.delete(0, cut);
            if (indentStart >= 0) indentStart = Math.max(0, indentStart - cut);
        }
        if (!showPending) {
            showPending = true;
            handler.postDelayed(show, SHOW_MS);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(show);
        Process p = process;
        process = null;
        stdin = null;
        if (p != null) p.destroy();
        io.shutdown();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}

package player.studiodroid.home;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioTheme;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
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
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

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

    private void sendLine() {
        String line = input.getText().toString();
        input.setText("");
        if (stdin == null) return;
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
            byte[] buf = new byte[4096];
            try {
                int n;
                while ((n = stream.read(buf)) >= 0) {
                    String text = new String(buf, 0, n);
                    // Strip ANSI escape sequences for clean display
                    text = text.replaceAll("\u001B\\[[0-9;]*[a-zA-Z]", "");
                    final String cleaned = text;
                    handler.post(() -> appendOutput(cleaned));
                }
            } catch (IOException ignored) {
            }
            handler.post(() -> appendOutput("\n[session ended]\n"));
        }, "terminal-reader").start();
    }

    private void appendOutput(String text) {
        buffer.append(text);
        // Trim old output to avoid OOM
        if (buffer.length() > MAX_CHARS) {
            buffer.delete(0, buffer.length() - MAX_CHARS);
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

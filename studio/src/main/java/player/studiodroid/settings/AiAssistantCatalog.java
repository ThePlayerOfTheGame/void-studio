package player.studiodroid.settings;

import android.content.Context;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import player.studiodroid.R;
import player.studiodroid.runtime.Runtime;

/** The coding assistants the AI Assistants screen can install into the Void rootfs (scripts/assistants.sh). */
public final class AiAssistantCatalog {

    /** The parts of the list. */
    enum Group {
        RECOMMENDED("Recommended", null),
        MORE("More", null),
        MORE_SETUP("Needs more setup", "These don't come with a model. Before you can chat, you choose a provider and connect "
                + "it yourself, in a terminal.");

        final String title, notice;

        Group(String title, String notice) {
            this.title = title;
            this.notice = notice;
        }
    }

    public static final class Assistant {
        public final String id, name, maker, binary;
        public final int icon;
        /** A one-colour logo, drawn in the theme's text colour. */
        public final boolean tinted;
        /** Installed size in MB, as measured. */
        public final int sizeMb;
        /** npm packages; none: assistants.sh knows where it comes from. */
        public final String[] packages;
        /** In the chat: its name, and whether the chat passes on the Studio tools. */
        String chatName;
        boolean mcpOverChat = true;
        Group group = Group.MORE;

        Assistant(String id, String name, String maker, int icon, boolean tinted, int sizeMb, String binary,
                  String... packages) {
            this.id = id;
            this.name = name;
            this.maker = maker;
            this.icon = icon;
            this.tinted = tinted;
            this.sizeMb = sizeMb;
            this.binary = binary;
            this.packages = packages;
            chatName = name;
        }

        private Assistant chat(String name, boolean mcpOverChat) {
            chatName = name;
            this.mcpOverChat = mcpOverChat;
            return this;
        }

        String size() {
            return sizeMb < 1000 ? sizeMb + " MB" : sizeMb / 1000 + "." + sizeMb / 100 % 10 + " GB";
        }

        private Assistant in(Group group) {
            this.group = group;
            return this;
        }

        /** Free space an install needs: the packed download sits next to the unpacked files, plus Node.js. */
        int neededMb() {
            return sizeMb * 3 / 2 + 100;
        }
    }

    // Sizes: with the adapter for the chat, for those that need one (assistants.sh adapter_of).
    // In the order of the list, group by group.
    public static final List<Assistant> ALL = Collections.unmodifiableList(Arrays.asList(
            new Assistant("opencode", "OpenCode", "Open source, any provider", R.drawable.ic_ai_opencode, true, 210,
                    "opencode", "opencode-ai").in(Group.RECOMMENDED),
            // (Not from npm. It reads the Studio tools from its own settings in the chat too.)
            new Assistant("agy", "Antigravity", "Google", R.drawable.ic_ai_agy, true, 360,
                    "agy").chat("Antigravity", false).in(Group.RECOMMENDED),
            new Assistant("codex", "Codex", "OpenAI", R.drawable.ic_ai_codex, true, 450,
                    "codex", "@openai/codex").in(Group.RECOMMENDED),
            // In the chat it is the Claude Agent SDK, whose terms don't allow the name "Claude Code".
            new Assistant("claude", "Claude Code", "Anthropic", R.drawable.ic_ai_claude, false, 420,
                    "claude", "@anthropic-ai/claude-code").chat("Claude", true).in(Group.RECOMMENDED),

            new Assistant("copilot", "GitHub Copilot", "GitHub", R.drawable.ic_ai_copilot, true, 250,
                    "copilot", "@github/copilot"),
            // (The makers of Grok and Qwen don't let others use their logos: the pictures are our own.)
            new Assistant("grok", "Grok Build", "SpaceXSI", R.drawable.ic_ai_grok, true, 60,
                    "grok", "@xai-official/grok"),
            new Assistant("kimi", "Kimi Code", "Moonshot AI", R.drawable.ic_ai_kimi, true, 60,
                    "kimi", "@moonshot-ai/kimi-code"),
            new Assistant("qwen", "Qwen Code", "Alibaba", R.drawable.ic_ai_qwen, true, 310,
                    "qwen", "@qwen-code/qwen-code"),

            // (No MCP: the Studio tools are an extension.)
            new Assistant("pi", "Pi", "Open source, any provider", R.drawable.ic_ai_pi, false, 250,
                    "pi", "@earendil-works/pi-coding-agent").chat("Pi", false).in(Group.MORE_SETUP),
            // (Runs on Bun, not Node.js.)
            new Assistant("omp", "Oh My Pi", "Open source, any provider", R.drawable.ic_ai_omp, false, 630,
                    "omp", "bun", "@oh-my-pi/pi-coding-agent").in(Group.MORE_SETUP),
            // (Not from npm: its own installer.)
            new Assistant("hermes", "Hermes Agent", "Nous Research", R.drawable.ic_ai_hermes, true, 3200,
                    "hermes").chat("Hermes", true).in(Group.MORE_SETUP)
    ));

    private AiAssistantCatalog() {}

    public static Assistant byId(String id) {
        for (Assistant a : ALL)
            if (a.id.equals(id)) return a;
        return null;
    }

    /** For those whose own command signs in (assistants.sh login): what it is going to be like. Null: another way. */
    static String signInHow(Assistant a) {
        switch (a.id) {
            case "copilot":
                return "In your browser. Copilot does this itself. It may then ask in the terminal where to keep the sign-in.";
            case "grok": return "In your browser. Grok Build does this itself. Check that the page shows the same code as the terminal.";
            case "kimi": return "In your browser. Kimi Code does this itself.";
            case "qwen": return "Choose your account in the terminal and Qwen Code opens your browser. When it is connected, tap Back. "
                    + "Qwen accounts are for private, non-commercial use.";
            case "hermes":
                return "Hermes needs a model provider. Choose one in the terminal: Nous Portal signs in with your browser, "
                        + "others may ask for an API key.";
            default: return null;
        }
    }

    /** What is typed in its terminal for its list of models. (OpenCode has keys for it, whatever is being written.) */
    static String modelKeys(Assistant a) {
        return a.id.equals("opencode") ? "\u0018m" : "/model";
    }

    public static boolean isInstalled(Context ctx, Assistant a) {
        // The link itself: where it points may only exist inside the rootfs.
        return Files.exists(new File(Runtime.rootfs(ctx), "root/.npm-global/bin/" + a.binary).toPath(),
                LinkOption.NOFOLLOW_LINKS);
    }
}

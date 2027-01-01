package player.studiodroid.settings;

/** An assistant's subagents: which call starts one, and how long a sign of one lasts. Of one in the background the call
 *  that started it is over at once, and nobody tells when it is done itself. */
final class AiHelper {
    /** Without a sign of it for so long (ms), it isn't waited for. (A long script takes a minute or two to write.) */
    static final long WORKS = 180_000;
    /** What it says may be its answer, the last of it. */
    static final long SAYS = 12_000;

    private AiHelper() {}

    /** TOOL: the call's tool, where the assistant says it. TYPED: what it was given names the kind of subagent. */
    static boolean starts(String tool, boolean typed) {
        return typed || "Agent".equals(tool) || "Task".equals(tool);
    }

    /** For how long it counts as at work after it used TOOL. Claude's give their answer back with one. */
    static long lasts(String tool) {
        return "SubagentHandback".equals(tool) ? 0 : WORKS;
    }
}

package player.studiodroid.settings;

import java.util.Locale;

/** An account the assistant's maker turns away although it is signed in: trying again or another model doesn't help. */
final class AiRefusal {
    /** Where GitHub shows whether an account has Copilot, and "Copilot CLI" on or off. */
    static final String COPILOT_SETTINGS = "https://github.com/settings/copilot/features";
    static final String COPILOT = "GitHub isn't letting this account use Copilot here.",
            COPILOT_HELP = "In your GitHub Copilot settings, check that your account has Copilot and that Copilot CLI is on. "
                    + "If you get Copilot from an organization, its admin has to allow Copilot CLI. "
                    + "A change there can take a few hours to work.";

    private AiRefusal() {}

    /** GitHub's own words: 403 "unauthorized: not authorized to use this Copilot feature", "Failed to list models: 403",
     *  "access denied by Copilot policy". */
    static boolean is(String assistant, String said) {
        if (!"copilot".equals(assistant) || said == null) return false;
        String s = said.toLowerCase(Locale.ROOT);
        return s.contains("authorized to use this copilot feature") || s.contains("licensed to use copilot")
                || s.contains("denied by copilot policy") || s.contains("list models: 403");
    }
}

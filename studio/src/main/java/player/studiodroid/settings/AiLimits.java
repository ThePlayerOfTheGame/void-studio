package player.studiodroid.settings;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/** What an account's plan still allows, as far as its assistant says, and which account to go on with. */
final class AiLimits {
    /** The protocol's "quota exceeded". */
    static final int EXCEEDED = -32003;
    /** In percent: full enough to change before the next message, and how much emptier the other one has to be. */
    static final double NEARLY = 90, EMPTIER = 15;
    /** An account whose limit is reached is left alone for so long if nobody says when that ends. */
    static final long UNKNOWN = 60 * 60_000L;

    private static final Pattern SAID = Pattern.compile("(hit|reached|exceeded|used up) (your|the|its) .{0,30}(limit|quota)|usage limit|out of (usage )?credits"
            + "|(weekly|daily|monthly|session|5-hour|rate) limit (was |has been )?(reached|hit|exceeded)|quota (was |has been )?(exceeded|exhausted|reached)"
            + "|insufficient_quota|resource_exhausted", Pattern.CASE_INSENSITIVE);

    private static final Pattern WHICH = Pattern.compile("^(?:You['\u2019]ve|You have) (?:hit|reached|exceeded|used up) your (?:(.{1,30}?) )?(limit|quota)\\b"
            + "|^(?:Claude (?:AI )?)?(usage|weekly|daily|monthly|session|5-hour|rate) limit reached\\b", Pattern.CASE_INSENSITIVE);

    private AiLimits() {}

    /** In a chat taken up again that is an answer like any other. */
    static boolean answer(String text) {
        String s = text.trim();
        return s.length() < 200 && s.indexOf('\n') < 0 && WHICH.matcher(s).find();
    }

    /** What to show for it: "Weekly limit reached" and the rest of what was said, may be "". ZONE: the device's, it goes without saying. */
    static String[] notice(String said, String zone) {
        String s = said.trim();
        java.util.regex.Matcher m = WHICH.matcher(s);
        if (!m.find()) return new String[] {"Limit reached", s};
        String which = m.group(3) != null ? m.group(3) + " limit" : (m.group(1) == null ? "" : m.group(1) + " ") + m.group(2);
        String rest = s.substring(m.end()).replace(" (" + zone + ")", "").replaceFirst("^[\\s.,;:|\u00b7\u2219\u2014-]+", "");
        return new String[] {capital(which) + " reached", capital(rest)};
    }

    private static String capital(String s) {
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
    }

    /** The assistant ended its work for that. (Not the ones on a message's or the context's length.) */
    static boolean is(int code, String said) {
        return code == EXCEEDED || said != null && SAID.matcher(said).find();
    }

    interface Account {
        String id();

        /** Signed in, and not to be left out. */
        boolean usable();

        /** In percent, of the fullest of its limits at NOW; not known: 0. */
        double used(long now);
    }

    /** The one with the most left, but CURRENT; null: none has any. MOST: in percent, used. */
    static <T extends Account> T best(List<T> all, String current, long now, double most) {
        T best = null;
        for (T a : all) {
            if (a.id().equals(current) || !a.usable() || a.used(now) >= Math.min(100, most)) continue;
            if (best == null || a.used(now) < best.used(now)) best = a;
        }
        return best;
    }

    /** "2:00 PM", "Mon 2:00 PM", "Jan 12"; "" when it is over or not known. */
    static String when(long at, long now, boolean day24, TimeZone zone, Locale locale) {
        if (at <= now) return "";
        Calendar a = Calendar.getInstance(zone), n = Calendar.getInstance(zone);
        a.setTimeInMillis(at);
        n.setTimeInMillis(now);
        boolean today = a.get(Calendar.YEAR) == n.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR);
        String time = day24 ? "HH:mm" : "h:mm a";
        SimpleDateFormat f = new SimpleDateFormat(today ? time : at - now < 6 * 86_400_000L ? "EEE " + time : "MMM d", locale);
        f.setTimeZone(zone);
        return f.format(new Date(at));
    }
}

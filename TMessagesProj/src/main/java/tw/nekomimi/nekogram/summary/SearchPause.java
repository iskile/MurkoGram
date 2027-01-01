package tw.nekomimi.nekogram.summary;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How long Telegram does not want to hear of a search in all the chats: until then the question needs no plan, which
 * costs a request to a model and could not be carried out.
 */
final class SearchPause {

    private static final Pattern SECONDS = Pattern.compile("FLOOD_\\w*?(\\d+)$");
    // without a number
    private static final int UNKNOWN = 60;
    // it is over before the plan is ready
    private static final int SHORT = 10;

    // by account, in seconds; only for the main thread
    private static final Map<Integer, Integer> ends = new HashMap<>();

    private SearchPause() {
    }

    static int parse(String error) {
        var matcher = SECONDS.matcher(error == null ? "" : error);
        if (!matcher.find()) {
            return UNKNOWN;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return UNKNOWN;
        }
    }

    static void remember(int account, String error, int now) {
        ends.merge(account, now + Math.min(parse(error), 24 * 60 * 60), Math::max);
    }

    /** Full minutes that are left, 0 if it can be searched. */
    static int getMinutes(int account, int now) {
        int left = ends.getOrDefault(account, 0) - now;
        return left <= SHORT ? 0 : (left + 59) / 60;
    }

    /** Telegram has answered a search. */
    static void forget(int account) {
        ends.remove(account);
    }
}

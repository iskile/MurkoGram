package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * How many posts are read at once, by the limits of {@link SummaryPrompt}. Four short ones, like the alerts of a week,
 * take as much as one: they cost less, and only all of them together answer a question.
 */
final class PostPlaces {

    // a quarter of what SummaryPrompt has for one post, an alert with its instructions is that long
    private static final int SHORT_CHARS = 350;
    private static final int IN_POST = 4;

    private int left;

    PostPlaces(int posts) {
        left = posts * IN_POST;
    }

    private static int count(String text) {
        return text.length() <= SHORT_CHARS ? 1 : IN_POST;
    }

    /** @return whether there was room for it */
    boolean take(String text) {
        int places = count(text);
        if (places > left) {
            return false;
        }
        left -= places;
        return true;
    }

    /** The first ones that there is still room for. */
    <T> List<T> take(List<T> all, Function<T, String> text) {
        int count = 0;
        while (count < all.size() && take(text.apply(all.get(count)))) {
            count++;
        }
        return new ArrayList<>(all.subList(0, count));
    }
}

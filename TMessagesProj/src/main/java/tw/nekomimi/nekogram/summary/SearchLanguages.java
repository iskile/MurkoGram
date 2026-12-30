package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * In which languages the channels of the user are searched: the ones that most of them write in, or the ones that the
 * user has chosen (NekoConfig.aiSearchLanguages).
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (SearchLanguagesTest).
 */
public final class SearchLanguages {

    /** The value of the setting for the languages of the channels, see {@link ChannelLanguages}. */
    public static final String BY_CHANNELS = "";
    /** For the language of the answers alone. */
    public static final String ANSWER = "answer";
    public static final int MAX = SearchPlan.MAX_LANGUAGES;

    /** One channel in another language is not a reason to search all of them in it. */
    static final int MIN_CHANNELS = 3;
    private static final double MIN_SHARE = 0.1;
    private static final int MIN_LETTERS = 25;
    private static final int MAX_CHARS = 200;
    /** The rest of a post is not needed for {@link #getSample}. */
    static final int MAX_POST_CHARS = 600;

    private SearchLanguages() {
    }

    /** The languages of the setting, empty if it names none. */
    public static List<String> parse(String value) {
        var languages = new ArrayList<String>();
        if (!value.equals(ANSWER)) {
            for (var language : value.split(",")) {
                if (!language.trim().isEmpty() && !languages.contains(language.trim()) && languages.size() < MAX) {
                    languages.add(language.trim());
                }
            }
        }
        return languages;
    }

    /** What the setting is after a tap on a language: without any it is the default again. One too many is not added. */
    public static String toggle(String value, String language) {
        var languages = new ArrayList<>(parse(value));
        if (!languages.remove(language) && languages.size() < MAX) {
            languages.add(language);
        }
        return String.join(",", languages);
    }

    /** What the language of a post can be told by, empty if it is too short for that. */
    static String getSample(String post) {
        // links and names of accounts look like English
        var text = String.join(" ", TextCopies.getWords(post.substring(0, Math.min(post.length(), MAX_POST_CHARS))));
        text = text.substring(0, Math.min(text.length(), MAX_CHARS));
        return Letters.count(text, Character::isLetter) < MIN_LETTERS ? "" : text;
    }

    /**
     * What a channel writes in: at least half of its posts are in it. So a joke or a quote in another language changes
     * nothing, and a channel that repeats every post in a second language has two.
     *
     * @param posts the languages of its posts that could be recognized
     */
    static List<String> getMain(List<String> posts) {
        var main = new ArrayList<String>();
        for (var language : posts) {
            if (!main.contains(language) && Collections.frequency(posts, language) * 2 >= posts.size()) {
                main.add(language);
            }
        }
        return main;
    }

    /**
     * @param answer   the language of the answers, always the first one
     * @param channels see {@link #getMain}, of every channel whose posts could be recognized
     */
    static List<String> choose(String answer, List<List<String>> channels) {
        var counts = new HashMap<String, Integer>();
        for (var channel : channels) {
            for (var language : channel) {
                counts.merge(language, 1, Integer::sum);
            }
        }
        var sorted = new ArrayList<>(counts.keySet());
        Collections.sort(sorted, (a, b) -> counts.get(a).equals(counts.get(b)) ? a.compareTo(b) : counts.get(b) - counts.get(a));
        var languages = new ArrayList<String>();
        languages.add(answer);
        for (var language : sorted) {
            if (languages.size() < MAX && !languages.contains(language) && counts.get(language) >= Math.max(MIN_CHANNELS, channels.size() * MIN_SHARE)) {
                languages.add(language);
            }
        }
        return languages;
    }
}

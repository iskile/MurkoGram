package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Finds the same post in other words of a search: what to look for, and whether a message is a copy. */
final class TextCopies {

    // fewer words are everywhere
    static final int MIN_WORDS = 4;
    private static final int PHRASE_WORDS = 7;
    private static final int RARE_WORDS = 4;
    private static final int SHINGLE = 3;
    private static final float SAME = 0.5f;

    // Android takes about as long to read such an expression as to go through a whole post
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern SIGNS = Pattern.compile("[^\\p{L}\\p{N}\\p{M}'’ʼ]+");

    private static final Pattern NUMBERS = Pattern.compile("[^0-9]+");

    private TextCopies() {
    }

    /** The same news, but later: "23 are injured" and not five. */
    static boolean hasOtherNumbers(String text, String other) {
        return !NUMBERS.matcher(text).replaceAll(" ").trim().equals(NUMBERS.matcher(other).replaceAll(" ").trim());
    }

    /** The words of a text without links, names of accounts and signs. */
    static List<String> getWords(String text) {
        var words = new ArrayList<String>();
        for (var part : SPACES.split(text.toLowerCase(Locale.ROOT))) {
            if (part.contains("://") || part.contains("t.me/") || part.startsWith("@") || part.startsWith("#")) {
                continue;
            }
            for (var word : SIGNS.split(part)) {
                if (!word.isEmpty()) {
                    words.add(word);
                }
            }
        }
        return words;
    }

    /**
     * What to search for, the best first. The search finds messages with all the words, so an edited copy is found by
     * another part of the text.
     */
    static List<String> getQueries(String text) {
        var queries = new LinkedHashSet<String>();
        // the first line that says something is the headline
        for (var line : text.split("\n")) {
            var words = getWords(line);
            if (words.size() >= MIN_WORDS) {
                queries.add(join(words, 0, PHRASE_WORDS));
                break;
            }
        }
        var words = getWords(text);
        if (words.size() > PHRASE_WORDS * 2) {
            queries.add(join(words, words.size() / 2, PHRASE_WORDS));
        } else if (queries.isEmpty() && !words.isEmpty()) {
            queries.add(join(words, 0, PHRASE_WORDS));
        }
        // long words are rare: names, places, terms
        var rare = new ArrayList<>(new LinkedHashSet<>(words));
        rare.sort((a, b) -> b.length() - a.length());
        if (rare.size() > RARE_WORDS) {
            queries.add(join(rare, 0, RARE_WORDS));
        }
        return new ArrayList<>(queries);
    }

    private static String join(List<String> words, int from, int count) {
        return String.join(" ", words.subList(from, Math.min(words.size(), from + count)));
    }

    /** One text is a copy of the other or of a part of it. */
    static boolean isCopy(String text, String other) {
        return isCopy(new Words(text), new Words(other));
    }

    private static boolean isCopy(Words words, Words others) {
        return getLikeness(words, others) >= SAME;
    }

    /**
     * Puts the copies together. A short post and an article that begins with it are two: the article says more.
     *
     * @return the positions of the texts, in the order of the first one of every group
     */
    static List<List<Integer>> group(List<String> texts) {
        var groups = new ArrayList<List<Integer>>();
        var firsts = new ArrayList<Words>();
        for (int i = 0; i < texts.size(); i++) {
            var words = new Words(texts.get(i));
            int group = 0;
            while (group < groups.size() && !(isAsLong(firsts.get(group), words) && isCopy(firsts.get(group), words))) {
                group++;
            }
            if (group == groups.size()) {
                groups.add(new ArrayList<>());
                firsts.add(words);
            }
            groups.get(group).add(i);
        }
        return groups;
    }

    private static boolean isAsLong(Words words, Words others) {
        return Math.min(words.words.size(), others.words.size()) * 2 >= Math.max(words.words.size(), others.words.size());
    }

    /** A text that is compared with many others. */
    private static final class Words {
        final List<String> words;
        final Set<String> shingles;

        Words(String text) {
            words = getWords(text);
            shingles = getShingles(words, SHINGLE);
        }
    }

    /** How much of the shorter text is in the longer one, in the same words and order, from 0 to 1. */
    private static float getLikeness(Words words, Words others) {
        if (Math.min(words.words.size(), others.words.size()) < MIN_WORDS) {
            return !words.words.isEmpty() && words.words.equals(others.words) ? 1 : 0;
        }
        var first = words.shingles;
        var second = others.shingles;
        var smaller = first.size() <= second.size() ? first : second;
        var bigger = smaller == first ? second : first;
        int same = 0;
        for (var shingle : smaller) {
            if (bigger.contains(shingle)) {
                same++;
            }
        }
        return (float) same / smaller.size();
    }

    private static Set<String> getShingles(List<String> words, int size) {
        var shingles = new HashSet<String>();
        for (int i = 0; i + size <= words.size(); i++) {
            shingles.add(join(words, i, size));
        }
        return shingles;
    }
}

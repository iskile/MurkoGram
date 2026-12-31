package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    // one word makes such a post another news: the name of a town, "began" and "is over"
    private static final int SHORT_WORDS = 12;
    // what has the same few words later is told once more: an alert, the traffic
    private static final int SOON_SECONDS = 60 * 60;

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

    /** A post that is compared with others. */
    record Post(String text, long channel, int date) {
    }

    /**
     * Puts the copies together: the same news of different channels. A channel does not copy itself, the third alert of
     * a night has the words of the first one. A short post and an article that begins with it are two: the article says more.
     *
     * @return the positions of the posts in groups, both in the order of the list
     */
    static List<List<Integer>> group(List<Post> posts) {
        var groups = new ArrayList<List<Integer>>();
        var firsts = new ArrayList<Words>();
        // short ones by their words, the others by the parts of the first text of a group
        var shorts = new HashMap<String, Integer>();
        var longs = new HashMap<String, List<Integer>>();
        var all = new ArrayList<Words>();
        for (int i = 0; i < posts.size(); i++) {
            var words = new Words(posts.get(i).text());
            all.add(words);
            Integer group = words.isShort() ? words.words.isEmpty() ? null : shorts.get(words.getKey()) : findLike(words, firsts, longs);
            if (group == null) {
                group = groups.size();
                groups.add(new ArrayList<>());
                firsts.add(words);
                if (words.isShort()) {
                    shorts.put(words.getKey(), group);
                } else {
                    for (var shingle : words.shingles) {
                        longs.computeIfAbsent(shingle, key -> new ArrayList<>()).add(group);
                    }
                }
            }
            groups.get(group).add(i);
        }
        var result = new ArrayList<List<Integer>>();
        for (var group : groups) {
            var channels = new HashSet<Long>();
            boolean isRepeated = false;
            for (int i : group) {
                isRepeated |= !channels.add(posts.get(i).channel());
            }
            if (!isRepeated && !all.get(group.get(0)).isShort()) {
                result.add(group);
                continue;
            }
            if (!all.get(group.get(0)).isShort() && 2 * group.size() < 3 * channels.size()) {
                // the news of many channels, and a few of them have written about it again
                var first = getFirsts(posts, group);
                group.removeAll(first);
                result.add(first);
            }
            result.addAll(split(posts, group, all));
        }
        Collections.sort(result, (a, b) -> Integer.compare(a.get(0), b.get(0)));
        return result;
    }

    /** The first group with such a text, null if there is none. */
    private static Integer findLike(Words words, List<Words> firsts, Map<String, List<Integer>> longs) {
        int[] same = new int[firsts.size()];
        for (var shingle : words.shingles) {
            for (int group : longs.getOrDefault(shingle, Collections.emptyList())) {
                same[group]++;
            }
        }
        for (int i = 0; i < same.length; i++) {
            if (same[i] > 0 && isAsLong(firsts.get(i), words) && (float) same[i] / Math.min(firsts.get(i).shingles.size(), words.shingles.size()) >= SAME) {
                return i;
            }
        }
        return null;
    }

    /** The first post of every channel. */
    private static List<Integer> getFirsts(List<Post> posts, List<Integer> group) {
        var firsts = new HashMap<Long, Integer>();
        for (int i : group) {
            firsts.merge(posts.get(i).channel(), i, (a, b) -> posts.get(b).date() < posts.get(a).date() ? b : a);
        }
        var sorted = new ArrayList<>(firsts.values());
        Collections.sort(sorted);
        return sorted;
    }

    /**
     * What a channel has written twice is not one news but its way to write about such things, like the instructions
     * of an alert. Then only the same words at about the same time are the same.
     */
    private static List<List<Integer>> split(List<Post> posts, List<Integer> group, List<Words> all) {
        var sorted = new ArrayList<>(group);
        Collections.sort(sorted, (a, b) -> Integer.compare(posts.get(a).date(), posts.get(b).date()));
        var times = new ArrayList<List<Integer>>();
        // the last one with these words
        var lasts = new HashMap<String, List<Integer>>();
        for (int i : sorted) {
            var key = all.get(i).getKey();
            var time = lasts.get(key);
            if (time == null || posts.get(i).date() - posts.get(time.get(0)).date() > SOON_SECONDS || hasChannel(posts, time, posts.get(i).channel())) {
                time = new ArrayList<>();
                times.add(time);
                lasts.put(key, time);
            }
            time.add(i);
        }
        for (var time : times) {
            Collections.sort(time);
        }
        return times;
    }

    private static boolean hasChannel(List<Post> posts, List<Integer> group, long channel) {
        for (int i : group) {
            if (posts.get(i).channel() == channel) {
                return true;
            }
        }
        return false;
    }

    /** The posts that tell the same news as this text, maybe with other numbers. */
    static List<Integer> findSame(String text, List<Post> posts) {
        var words = new Words(text);
        var same = new ArrayList<Integer>();
        for (int i = 0; i < posts.size(); i++) {
            var others = new Words(posts.get(i).text());
            if (words.isShort() || others.isShort() ? words.words.equals(others.words) && !words.words.isEmpty() : isAsLong(words, others) && isCopy(words, others)) {
                same.add(i);
            }
        }
        return same;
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

        boolean isShort() {
            return words.size() <= SHORT_WORDS;
        }

        String getKey() {
            return String.join(" ", words);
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

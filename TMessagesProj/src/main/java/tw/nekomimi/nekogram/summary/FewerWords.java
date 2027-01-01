package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * All the words of a search have to be in a post: with one word that the others leave out, or with a town in another
 * form, it finds nothing. What has given next to nothing is looked for once more, with two of its words at a time.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (FewerWordsTest).
 */
final class FewerWords {

    // a search with fewer posts has most likely a word too many
    private static final int FEW = 3;
    // "бізнес-центр" is two words for Telegram, and "Х-59" is of no use in halves
    private static final int MIN_HALF = 4;

    private static final Pattern SPACES = Pattern.compile("[^\\p{L}\\p{N}\\p{M}_'’ʼ#@.-]+");
    private static final Pattern HALVES = Pattern.compile("\\p{L}{" + MIN_HALF + ",}(-\\p{L}{" + MIN_HALF + ",})+");
    private static final Pattern EDGES = Pattern.compile("^[.'’ʼ-]+|[.'’ʼ-]+$");

    /** Telegram leaves most endings out, but these names are other words for it than all their other forms, and news is about what is there. */
    private static final Map<String, String> TOWNS = new HashMap<>();

    static {
        String[] towns = {
                "Київ", "Києві", "Харків", "Харкові", "Львів", "Львові", "Чернігів", "Чернігові", "Миколаїв", "Миколаєві",
                "Киев", "Киеве", "Харьков", "Харькове", "Львов", "Львове", "Чернигов", "Чернигове", "Николаев", "Николаеве",
                "Ростов", "Ростове", "Саратов", "Саратове", "Тамбов", "Тамбове",
        };
        for (int i = 0; i < towns.length; i += 2) {
            TOWNS.put(towns[i].toLowerCase(Locale.ROOT), towns[i + 1]);
        }
    }

    /** They are also names of people: "Юрий Николаев". */
    private static final Set<String> SURNAMES = new HashSet<>(Arrays.asList("николаев", "львов"));

    // Telegram leaves them out
    private static final Set<String> IGNORED = new HashSet<>(Arrays.asList("у", "в", "на", "з", "и"));

    // short ones without a capital letter are left out anyway
    private static final Set<String> PREPOSITIONS = new HashSet<>(Arrays.asList("у", "в", "на", "з", "із", "зі", "до", "по", "за", "та", "що", "це", "не", "и", "с", "из", "со", "во", "от", "об", "in", "on", "at", "of", "to", "by", "для", "про", "при", "від", "над", "під", "без", "між", "або", "через", "після", "под", "или", "что", "как", "между", "после", "the", "and", "for", "from", "with"));

    private final LinkedHashMap<String, Integer> found = new LinkedHashMap<>();

    /** @param posts how many of them a search with these words has given, in one of the times that it was made for */
    void add(String words, int posts) {
        Integer before = found.get(words);
        found.put(words, posts + (before == null ? 0 : before));
    }

    /**
     * What to look for instead of the searches that have been added since the last time. These have nothing more to try.
     *
     * @param known the searches that have been made
     */
    List<String> take(int max, Collection<String> known) {
        var keys = new HashSet<Set<String>>();
        for (var words : known) {
            keys.add(getKey(words));
        }
        var instead = new ArrayList<List<String>>();
        int longest = 0;
        for (var search : found.entrySet()) {
            if (search.getValue() < FEW) {
                var fewer = get(search.getKey());
                instead.add(fewer);
                longest = Math.max(longest, fewer.size());
            }
        }
        found.clear();
        var taken = new ArrayList<String>();
        // they take turns: every search has something in it that the others have not
        for (int i = 0; i < longest; i++) {
            for (var fewer : instead) {
                if (i < fewer.size() && taken.size() < max && keys.add(getKey(fewer.get(i)))) {
                    taken.add(fewer.get(i));
                }
            }
        }
        return taken;
    }

    /**
     * The words that the most of the searches have, each alone: what is called in another way than the model thinks, or
     * in a few words, is found so. They find much else too.
     *
     * @param known the searches that have been made
     */
    static List<String> getMain(Collection<String> searches, Collection<String> known, int max) {
        // the first form of a word stands for the others
        var counts = new LinkedHashMap<String, Integer>();
        for (var search : searches) {
            var seen = new HashSet<String>();
            for (var word : split(search)) {
                if (word.length() < MIN_HALF || PREPOSITIONS.contains(word.toLowerCase(Locale.ROOT)) || !Character.isLetter(word.charAt(0))) {
                    continue;
                }
                String same = word;
                for (var other : counts.keySet()) {
                    if (isSame(other, word)) {
                        same = other;
                        break;
                    }
                }
                if (seen.add(same)) {
                    Integer count = counts.get(same);
                    counts.put(same, count == null ? 1 : count + 1);
                }
            }
        }
        var sorted = new ArrayList<>(counts.keySet());
        Collections.sort(sorted, (a, b) -> Integer.compare(counts.get(b), counts.get(a)));
        var keys = new HashSet<Set<String>>();
        for (var words : known) {
            keys.add(getKey(words));
        }
        var main = new ArrayList<String>();
        for (var word : sorted) {
            // one that only a single search has is a detail, if there are others
            if (main.size() < max && (counts.get(word) > 1 || searches.size() == 1) && keys.add(getKey(word))) {
                main.add(word);
            }
        }
        return main;
    }

    /** "тривога" and "тривоги": the beginning is the same, and the ends are short. */
    private static boolean isSame(String word, String other) {
        int length = Math.min(word.length(), other.length());
        return Math.max(word.length(), other.length()) - length < MIN_HALF && word.regionMatches(true, 0, other, 0, Math.max(3, length - 2));
    }

    /** The same for searches that find the same: a hyphen is a space, and a few short words say nothing. */
    private static Set<String> getKey(String words) {
        var key = new HashSet<String>();
        for (var word : split(words)) {
            key.add(word.toLowerCase(Locale.ROOT));
        }
        key.removeAll(IGNORED);
        return key;
    }

    private static List<String> split(String search) {
        var words = new ArrayList<String>();
        for (var part : SPACES.split(search)) {
            for (var word : HALVES.matcher(part).matches() ? part.split("-") : new String[]{part}) {
                word = EDGES.matcher(word).replaceAll("");
                if (!word.isEmpty()) {
                    words.add(word);
                }
            }
        }
        return words;
    }

    /** Two of the words at a time, the first ones first; empty if there is nothing to leave out and no other form. */
    static List<String> get(String search) {
        var words = new LinkedHashMap<String, String>();
        String before = "";
        for (var word : split(search)) {
            String lower = word.toLowerCase(Locale.ROOT);
            // a short word with a capital letter is a name, such as "ЄС"
            if ((word.length() > 2 || !word.equals(lower) || Character.isDigit(word.charAt(0))) && !PREPOSITIONS.contains(lower)) {
                String town = SURNAMES.contains(lower) && isName(before) ? null : TOWNS.get(lower);
                words.putIfAbsent(town == null ? lower : town.toLowerCase(Locale.ROOT), town == null ? word : town);
            }
            before = word;
        }
        var list = new ArrayList<>(words.values());
        var pairs = new ArrayList<String>();
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                pairs.add(list.get(i) + " " + list.get(j));
            }
        }
        pairs.removeIf(pair -> getKey(pair).equals(getKey(search)));
        return pairs;
    }

    /** With a capital letter only at the beginning, and no town. */
    private static boolean isName(String word) {
        return word.length() > 1 && Character.isUpperCase(word.charAt(0)) && Character.isLowerCase(word.charAt(1)) && !TOWNS.containsKey(word.toLowerCase(Locale.ROOT));
    }
}

package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The town of the user in the titles of groups and in questions, in every form of its name: "Київ" is in "Підслухано в
 * Києві", "Одеса" in "Одеські мами" too. {@link WordRule} is too wide for it: "рівень" would be a form of "Рівне" there.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (TownTest).
 */
public final class Town {

    private static final Pattern NO_LETTERS = Pattern.compile("[^\\p{L}]+");
    // "АвтоКиїв"
    private static final Pattern JOINT = Pattern.compile("(?<=\\p{Ll})(?=\\p{Lu})");
    // "Київстар", "Харківобленерго", but no "барахолка" for "Бар" and no "рівнем" for "Рівне"
    private static final int MIN_GLUED = 4;
    private static final String GLUED = "\\p{L}{3,}";
    // the beginning of a longer name is enough for those who live there and for the land around: "Вінничани", "Вінниччина"
    private static final int MIN_CUT = 6;
    private static final Pattern ADJECTIVE = Pattern.compile("(.*(?:[зцс]ьк|[цс]к))(?:ий|ый|ой|а|ая|е|ое)");
    private static final String OF_ADJECTIVE = "сь?к\\p{L}{1,3}";

    // null if there is no name
    private final Pattern pattern;
    // a list is sorted by it, which asks for one title many times
    private final Map<String, Boolean> known = new ConcurrentHashMap<>();

    /** @param name as the user has written it, empty if there is none */
    public Town(String name) {
        var words = normalize(name).split(" ");
        if (words[0].isEmpty()) {
            pattern = null;
            return;
        }
        boolean single = words.length == 1;
        var parts = new ArrayList<String>();
        for (var word : words) {
            parts.add("(?:" + getForms(word, single) + ")");
        }
        int end = words.length - 1;
        String last = words[end];
        parts.set(end, "(?:" + getForms(last, single) + "|" + getDerived(last) + (last.length() < MIN_GLUED ? "" : "|" + last + GLUED) + ")");
        // Кривий Ріг - криворізький
        String joined = words.length != 2 ? "" : "|" + getRoot(words[0]) + "о(?:" + getAdjectives(last) + ")";
        pattern = Pattern.compile("(?<!\\p{L})(?:" + String.join(" ", parts) + joined + ")(?!\\p{L})");
    }

    public boolean isEmpty() {
        return pattern == null;
    }

    /** @param text a title or a question, can be null */
    public boolean isIn(String text) {
        return pattern != null && text != null && known.computeIfAbsent(text, key -> pattern.matcher(normalize(key)).find());
    }

    private static String normalize(String text) {
        return text == null ? "" : NO_LETTERS.matcher(WordRule.normalize(JOINT.matcher(text).replaceAll(" "))).replaceAll(" ").trim();
    }

    /** The cases of a name. @param single it has no other words, which would tell it from a usual word */
    private static String getForms(String word, boolean single) {
        int end = word.length() - 1;
        if (end < 2) {
            return word;
        }
        // Хмельницький, Кам'янське: an adjective itself
        var adjective = ADJECTIVE.matcher(word);
        if (adjective.matches()) {
            return adjective.group(1) + "\\p{L}{1,3}";
        }
        String stem = word.substring(0, end).replaceFirst("(.)\\1$", "$1");
        return word + "|" + switch (word.charAt(end)) {
            case 'а', 'я' -> join(stem, "а я и і ї ы у ю о е ою ею єю ої ій ой ей ям");
            // "в сумі" is not in Суми
            case 'и', 'ы' -> join(stem, "и ы ів ов ам ами ах") + getBare(stem, single);
            case 'і', 'ї' -> join(stem, "і ї ів їв ей ам ям ами ями ах ях" + (single ? "" : " их іх им ім ими іми")) + getBare(stem, single);
            case 'о' -> join(stem, "о а у ом і е ові");
            // Рівне - Рівного, Мукачеве - Мукачева
            case 'е', 'є' -> join(stem, stem.endsWith("ь") ? "е я ю ем и" : stem.matches(".*[еє]в") ? "е а у ом им і ого ому" : "е ого ому им ім ом");
            case 'й' -> join(stem, "й я ю єм ї єві ем и") + (word.endsWith("ий") && (!single || end > 4) ? "|" + join(word.substring(0, end - 1), "ий ый ого ому им ім ом") : "");
            default -> getClosed(word.replaceFirst("ь$", ""));
        };
    }

    /** Черкаси - Черкас, Ромни - Ромен, but not "сум" of Суми, which is a usual word. */
    private static String getBare(String stem, boolean single) {
        return single && stem.length() < MIN_GLUED ? "" : "|" + stem + stem.charAt(stem.length() - 1) + "?|" + String.join("|", getOpened(stem));
    }

    /** A name that ends with a consonant: its last vowel can be another one in the other cases. */
    private static String getClosed(String stem) {
        var stems = new LinkedHashSet<String>();
        stems.add(stem);
        // Львів - Львова, Канів - Канева, Київ - Києва
        stems.add(stem.replaceFirst("і(?=[^аеиіоуяюєїыэ]$)", "о"));
        stems.add(stem.replaceFirst("і(?=[^аеиіоуяюєїыэ]$)", "е"));
        stems.add(stem.replaceFirst("ї(?=[^аеиіоуяюєїыэ]$)", "є"));
        // Городок - Городка, Кам'янець - Кам'янця
        stems.add(stem.replaceFirst("(?<=..)[оеє](?=[кц]$)", ""));
        var result = new ArrayList<String>();
        for (var one : stems) {
            result.add(join(one, "а я у ю ом ем єм і ї е ові еві єві s"));
        }
        return String.join("|", result);
    }

    /** The last letter can be twice there, as in "Уманню" and "Одесса", or another one, as in "Празі". */
    private static String join(String stem, String endings) {
        String soft = getSoft(stem);
        return stem + stem.charAt(stem.length() - 1) + "?(?:" + endings.replace(' ', '|') + ")" + (soft.equals(stem) ? "" : "|" + soft + "і");
    }

    /** Прага - Празі and празький, Кременчук - Кременчуці and кременчуцький, Калуш - калуський. */
    private static String getSoft(String stem) {
        int last = stem.length() - 1;
        return stem.substring(0, last) + switch (stem.charAt(last)) {
            case 'г', 'ж' -> 'з';
            case 'к', 'ч' -> 'ц';
            case 'х', 'ш' -> 'с';
            default -> stem.charAt(last);
        };
    }

    /** Without the ending. */
    private static String getRoot(String word) {
        return word.length() < 3 ? word : word.replaceFirst("(?<=..)(?:ий|ый|ье|[аеиіоуяюєїыэйь])$", "").replaceFirst("(.)\\1$", "$1");
    }

    /** With a vowel between the last two consonants: Ромни - роменський, Церква - церківський. */
    private static List<String> getOpened(String root) {
        var parts = Pattern.compile("(.+[^аеиіоуяюєїыэ])([^аеиіоуяюєїыэь])").matcher(root);
        return parts.matches() ? List.of(parts.group(1) + "е" + parts.group(2), parts.group(1) + "і" + parts.group(2)) : List.of(root);
    }

    private static String getAdjectives(String word) {
        String root = getRoot(word);
        Set<String> roots = new LinkedHashSet<>(List.of(root));
        roots.addAll(getOpened(root));
        // Мукачево - мукачівський, Каховка - каховський
        roots.add(root.replaceFirst("[оеє](?=в$)", "і"));
        roots.add(root.replaceFirst("(?<=[^аеиіоуяюєїыэ])к$", ""));
        var result = new ArrayList<String>();
        // Донецьк - донецький
        if (root.matches(".*(?:[зцс]ьк|[цс]к)")) {
            result.add(root + "\\p{L}{1,3}");
        }
        for (var one : roots) {
            result.add(one + "(?:[аеиіїя]?н|[оеєії]в|й|ь)?" + OF_ADJECTIVE);
            if ("зцс".indexOf(getSoft(one).charAt(one.length() - 1)) >= 0) {
                result.add(getSoft(one) + (getSoft(one).endsWith("ц") ? "ь?" : "ь") + "к\\p{L}{1,3}");
            }
        }
        return String.join("|", result);
    }

    private static String getDerived(String word) {
        if (word.length() < 3) {
            return word;
        }
        String root = getRoot(word);
        return getAdjectives(word) + "|" + (word.length() < MIN_CUT ? root + "(?:ен)?(?:щин|[щч]ан|ян)" : word.substring(0, word.length() - 2) + "\\p{L}{0,4}(?:[щч]ин|[яа]н|ит|ц)")
                + "(?:а|и|і|у|ою|ів|ам|ами|ах|ин|ка|ки)?";
    }
}

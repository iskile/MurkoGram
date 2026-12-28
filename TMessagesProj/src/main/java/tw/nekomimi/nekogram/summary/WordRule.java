package tw.nekomimi.nekogram.summary;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Some words to look for in a text, without regular expressions:
 * <ul>
 * <li>{@code тривога} finds the word in every form of it: тривоги, тривогу, тривозі;</li>
 * <li>{@code повітряна тривога} finds the words close to each other, in any order and form, with some others between them;</li>
 * <li>{@code "відбій тривоги"} finds exactly this;</li>
 * <li>{@code київ*} finds everything that begins so, {@code *міст*} everything with it inside;</li>
 * <li>{@code #тривога} finds the hashtag.</li>
 * </ul>
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (WatchTest).
 */
final class WordRule {

    // other words between the ones of a phrase
    private static final int GAP = 3;
    private static final int MIN_STEM = 3;
    private static final String VOWELS = "аеєиіїоуюяыэ";

    // of nouns and adjectives: Ukrainian, Russian and English
    private static final Set<String> ENDINGS = new HashSet<>(Arrays.asList(("а я о е є у ю и і ї ь й ы э "
            + "ом ем єм ям ам им їм ым ою ею єю ам ах ях их їх ых ів їв ов ев єв ей ій їй ий ый ой ую юю ая яя ое ее ої ие ые ья ьи ью "
            + "ами ями ими їми ыми ого ього его ому ьому ему ові еві єві ьої ьою іх ім іми s es 's ’s").split(" ")));
    private static final Set<String> VERB_ENDINGS = new HashSet<>(Arrays.asList(("в ла ло ли ти ть й є ю "
            + "ив ила ило или ити ить ять ють уть ать єть еть ишь ит ят ют ут ат ет ают яют ает яет ають яють ає ує ують ємо имо емо ите ете єте йте іть еш иш єш "
            + "ав ала ало али ати ал ял ял ил ел ять ають то но ено ув ула уло ули ути ет ем ed ing").split(" ")));
    // from "вода" to "від", from "почта" to "почти": they are in every post
    private static final Set<String> SMALL = new HashSet<>(Arrays.asList(("від він між під біля мене мені мен меня мне вас ваш нас наш кого але лише лиш лишь при про почти пока коли був була було були буде был была было были").split(" ")));
    private static final Pattern DOUBLE = Pattern.compile("([нтдлсзцчш])\\1(?=(?:я|ю|і|ям|ях|ями)$)");
    private static final String APOSTROPHES = "'’ʼ`‘´′";
    // 3.1 is the number of a queue and not two numbers
    private static final Pattern WORD = Pattern.compile("#?(?:\\p{N}+(?:\\.\\p{N}+)+(?![\\p{L}\\p{N}])|[\\p{L}\\p{N}\\p{M}" + APOSTROPHES + "]+)");
    private static final Pattern RULE_WORD = Pattern.compile("\\p{N}+(?:\\.\\p{N}+)+(?![\\p{L}\\p{N}*])|[\\p{L}\\p{N}\\p{M}*" + APOSTROPHES + "]+");
    private static final Pattern TAG = Pattern.compile("#[\\p{L}\\p{N}\\p{M}_]+");

    /** A text that several rules are tried on. */
    static final class Text {
        final List<String> words = new ArrayList<>();
        // as they are written, for the user
        final List<String> shown = new ArrayList<>();
        final Set<String> tags = new HashSet<>();

        Text(String text) {
            text = clean(text);
            var matcher = WORD.matcher(text);
            while (matcher.find()) {
                String word = matcher.group().startsWith("#") ? matcher.group().substring(1) : matcher.group();
                if (!normalize(word).isEmpty()) {
                    words.add(normalize(word));
                    shown.add(word);
                }
            }
            var tag = TAG.matcher(text);
            while (tag.find()) {
                tags.add(normalize(tag.group()));
            }
        }

        /** Without the places that something comes from: rockets "з боку Одеси" are not in Одеса. */
        Text withoutOrigins() {
            var text = new Text("");
            for (int i = 0; i < words.size(); i++) {
                int before = i - 1;
                while (before > 0 && SIDES.contains(words.get(before))) {
                    before--;
                }
                if (before < 0 || !FROM.contains(words.get(before))) {
                    text.words.add(words.get(i));
                    text.shown.add(shown.get(i));
                }
            }
            text.tags.addAll(tags);
            return text;
        }
    }

    private static final Set<String> FROM = new HashSet<>(Arrays.asList("з із зі від через повз с со из от мимо".split(" ")));
    private static final Set<String> SIDES = new HashSet<>(Arrays.asList("боку напрямку сторони району стороны направления района".split(" ")));

    /** As the user has written it. */
    final String source;
    private final String tag;
    private final boolean exact;
    private final List<String> words = new ArrayList<>();

    WordRule(String source) {
        this.source = source.trim();
        source = clean(this.source);
        exact = this.source.length() > 2 && isQuote(this.source.charAt(0)) && isQuote(this.source.charAt(this.source.length() - 1));
        tag = TAG.matcher(source).matches() ? normalize(source) : null;
        for (var matcher = RULE_WORD.matcher(source); matcher.find(); ) {
            var word = normalize(matcher.group());
            if (!word.replace("*", "").isEmpty()) {
                words.add(word);
            }
        }
    }

    static boolean isTag(String text) {
        return TAG.matcher(clean(text)).matches();
    }

    boolean isSameTag(String other) {
        return tag != null && tag.equals(new WordRule(other).tag);
    }

    private static boolean isQuote(char c) {
        return "\"«»“”„".indexOf(c) >= 0;
    }

    static String normalize(String text) {
        text = Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).replaceAll("[\\p{M}" + APOSTROPHES + "]", "").replace('ё', 'е').replace('ґ', 'г');
        return withoutLatin(text);
    }

    /** "❗️Київ": the sign after the emoji is a mark for \\p{M} and must not become a part of the word. */
    private static String clean(String text) {
        return Normalizer.normalize(SummaryPrompt.withoutHidden(text), Normalizer.Form.NFC).replaceAll("[\uFE00-\uFE0F\u20E3]", " ");
    }

    private static final Pattern LETTERS = Pattern.compile("\\p{L}+");
    private static final String LATIN = "abcehikmoptxy";
    private static final String CYRILLIC = "авсенікмортху";

    /** "Киiв", "свiтло": Latin letters in a Cyrillic word look the same. */
    private static String withoutLatin(String text) {
        var result = new StringBuilder(text);
        for (var words = LETTERS.matcher(text); words.find(); ) {
            int latin = 0;
            for (int i = words.start(); i < words.end(); i++) {
                latin += text.charAt(i) <= 'z' ? 1 : 0;
            }
            for (int i = words.start(); i < words.end() && latin * 2 <= words.end() - words.start(); i++) {
                int at = LATIN.indexOf(text.charAt(i));
                if (at >= 0) {
                    result.setCharAt(i, CYRILLIC.charAt(at));
                }
            }
        }
        return result.toString();
    }

    static List<WordRule> of(Collection<String> sources) {
        var rules = new ArrayList<WordRule>();
        for (var source : sources) {
            var rule = new WordRule(source);
            if (!rule.words.isEmpty()) {
                rules.add(rule);
            }
        }
        return rules;
    }

    /** What one of the rules finds, null if none of them does. */
    static String find(List<WordRule> rules, Text text) {
        for (var rule : rules) {
            var found = rule.find(text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** The words of the text as they are written in it, null if there are none. */
    String find(Text text) {
        if (tag != null) {
            return text.tags.contains(tag) ? source : null;
        }
        if (words.isEmpty()) {
            return null;
        }
        for (int start = 0; start < text.words.size(); start++) {
            if (exact) {
                if (isExactAt(text, start)) {
                    return String.join(" ", text.shown.subList(start, start + words.size()));
                }
                continue;
            }
            if (!matchesAny(text.words.get(start))) {
                continue;
            }
            int end = findAll(text, start);
            if (end >= 0) {
                return String.join(" ", text.shown.subList(start, end));
            }
        }
        return null;
    }

    private boolean isExactAt(Text text, int start) {
        if (start + words.size() > text.words.size()) {
            return false;
        }
        for (int i = 0; i < words.size(); i++) {
            if (!isLike(words.get(i), text.words.get(start + i), true)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesAny(String word) {
        for (var own : words) {
            if (isLike(own, word, false)) {
                return true;
            }
        }
        return false;
    }

    /** All the words, each one on a place of its own. @return the place after the last one, -1 if some are missing */
    private int findAll(Text text, int start) {
        var missing = new ArrayList<>(words);
        int limit = Math.min(text.words.size(), start + words.size() + (words.size() > 1 ? GAP : 0));
        for (int i = start; i < limit; i++) {
            for (int j = 0; j < missing.size(); j++) {
                if (isLike(missing.get(j), text.words.get(i), false)) {
                    missing.remove(j);
                    break;
                }
            }
            if (missing.isEmpty()) {
                return i + 1;
            }
        }
        return -1;
    }

    private static boolean isLike(String own, String word, boolean exact) {
        if (own.indexOf('*') >= 0) {
            return matchesMask(own, word);
        }
        return exact ? own.equals(word) : isForm(own, word);
    }

    /** "*" stands for anything. */
    static boolean matchesMask(String mask, String text) {
        var parts = mask.split("\\*+", -1);
        if (!text.startsWith(parts[0]) || !text.endsWith(parts[parts.length - 1])) {
            return false;
        }
        int at = parts[0].length();
        for (int i = 1; i < parts.length - 1; i++) {
            int found = text.indexOf(parts[i], at);
            if (found < 0) {
                return false;
            }
            at = found + parts[i].length();
        }
        return at + parts[parts.length - 1].length() <= text.length();
    }

    // --- the forms of a word ---

    /** The words differ only in their ending, as тривога and тривозі do. */
    static boolean isForm(String word, String other) {
        if (word.equals(other)) {
            return true;
        }
        // all the forms begin with the same letter
        if (word.length() < MIN_STEM || other.length() < MIN_STEM || word.charAt(0) != other.charAt(0) || SMALL.contains(word) || SMALL.contains(other) || word.chars().anyMatch(Character::isDigit) || other.chars().anyMatch(Character::isDigit)) {
            return false;
        }
        return isSameStem(word, other) || isSameStem(withoutReflexive(word), withoutReflexive(other)) || isSameStem(withoutDouble(word), withoutDouble(other)) || isSameStem(withoutGiven(word), withoutGiven(other))
                || isChangedStem(word, other) || isChangedStem(other, word);
    }

    /** відключення - відключень */
    private static String withoutDouble(String word) {
        return DOUBLE.matcher(word).replaceFirst("$1");
    }

    /** продам, здам, сдам - продаю, здається, сдаю */
    private static String withoutGiven(String word) {
        return word.endsWith("дам") ? word.substring(0, word.length() - 1) + "ю" : withoutReflexive(word);
    }

    private static String withoutReflexive(String word) {
        return word.length() > 5 && (word.endsWith("ся") || word.endsWith("сь")) ? word.substring(0, word.length() - 2) : word;
    }

    private static boolean isSameStem(String word, String other) {
        int common = 0;
        while (common < word.length() && common < other.length() && word.charAt(common) == other.charAt(common)) {
            common++;
        }
        for (int stem = common; stem >= MIN_STEM; stem--) {
            if (areEndings(word.substring(stem), other.substring(stem))) {
                return true;
            }
        }
        // дія - дії, бої - боїв
        if (common >= 2 && VOWELS.indexOf(word.charAt(1)) >= 0 && word.length() > 2 && other.length() > 2 && "яїєюй".indexOf(word.charAt(2)) >= 0 && "яїєюй".indexOf(other.charAt(2)) >= 0
                && ENDINGS.contains(word.substring(2)) && ENDINGS.contains(other.substring(2))) {
            return true;
        }
        // тривога - тривозі, рука - руці
        return common >= MIN_STEM - 1 && common < word.length() && common < other.length() && areAlike(word.charAt(common), other.charAt(common))
                && areAlternated(word.charAt(common), word.substring(common + 1), other.charAt(common), other.substring(common + 1));
    }

    private static boolean areEndings(String one, String two) {
        return (one.isEmpty() || ENDINGS.contains(one)) && (two.isEmpty() || ENDINGS.contains(two))
                || VERB_ENDINGS.contains(one) && VERB_ENDINGS.contains(two)
                // attack - attacked, the other languages have an ending in every form: порт is no form of портал
                || (one.isEmpty() || two.isEmpty()) && (one + two).matches("ed|ing");
    }

    /** Of nouns only before "і" (дорога - дорозі), of verbs anywhere (оголосили - оголошують). */
    private static boolean areAlternated(char one, String ending, char two, String other) {
        return VERB_ENDINGS.contains(ending) && VERB_ENDINGS.contains(other)
                || areEndings(ending, other) && ("зцс".indexOf(one) >= 0 && ending.equals("і") || "зцс".indexOf(two) >= 0 && other.equals("і"));
    }

    private static boolean areAlike(char one, char two) {
        for (var group : new String[]{"гзж", "кцч", "хсш"}) {
            if (group.indexOf(one) >= 0 && group.indexOf(two) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** The last vowel changes or falls out: Харків - Харкова, міст - мосту, будинок - будинку. */
    private static boolean isChangedStem(String base, String other) {
        String stem = base.endsWith("ь") ? base.substring(0, base.length() - 1) : base;
        int vowel = stem.length() - 1;
        while (vowel > 0 && VOWELS.indexOf(stem.charAt(vowel)) < 0) {
            vowel--;
        }
        // one or two consonants: Харків, міст
        int consonants = stem.length() - 1 - vowel;
        if (vowel < 1 || consonants < 1 || consonants > 2) {
            return false;
        }
        String before = stem.substring(0, vowel);
        String after = stem.substring(vowel + 1);
        var stems = new ArrayList<String>();
        switch (stem.charAt(vowel)) {
            case 'і' -> {
                stems.add(before + "о" + after);
                stems.add(before + "е" + after);
                // приліт - прильоту, колір - кольору
                stems.add(before + "ьо" + after);
                if (after.equals("й")) {
                    // відбій - відбоєм
                    stems.add(before + "о");
                }
            }
            case 'ї' -> stems.add(before + "є" + after);
            case 'о', 'е', 'є' -> {
                if (consonants == 1 && (base.length() >= 5 || base.length() > stem.length())) {
                    stems.add(before + after);
                    stems.add(before + "ь" + after);
                }
            }
        }
        for (var changed : stems) {
            if (other.length() > changed.length() && other.startsWith(changed) && ENDINGS.contains(other.substring(changed.length()))) {
                return true;
            }
        }
        return false;
    }
}

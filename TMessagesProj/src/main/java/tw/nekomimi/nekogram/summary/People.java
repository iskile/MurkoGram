package tw.nekomimi.nekogram.summary;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The names of people in an answer. A nickname can be any word or one letter, so a model marks it, "[[Ann]]", and the
 * user sees the name in the colour that it has in the chat; a tap opens the profile.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (PeopleTest).
 */
final class People {

    /**
     * @param name   as it was in the prompt
     * @param author wrote one of the messages that the text is about
     */
    record Person(long id, String name, boolean author) {

        Person(long id, String name) {
            this(id, name, false);
        }
    }

    /** @param id 0 if it is not clear who it is */
    record Name(int start, int end, long id) {
    }

    record Text(String text, List<Name> names) {
    }

    private static final Pattern MARKED = Pattern.compile("\\[\\[\\s*([^\\[\\]\\s][^\\[\\]\\n]{0,79}?)\\s*]]");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_@#]+");
    private static final Pattern EMOJI = Pattern.compile("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}\\x{20E3}\\x{E0020}-\\x{E007F}]+");
    // an ending changes with the grammatical case: Степан – Степана, Olena – Olenu
    private static final int MAX_ENDING = 3;
    // a shorter one can be a usual word
    private static final int MIN_UNMARKED = 4;

    private People() {
    }

    static String mark(String name) {
        return "[[" + name + "]]";
    }

    /** For a prompt and for a text without spans. */
    static String plain(String text) {
        return text.contains("[[") ? MARKED.matcher(text).replaceAll("$1") : text;
    }

    static boolean isMarked(String text) {
        return text.contains("[[") && MARKED.matcher(text).find();
    }

    /** With "**" around the names. */
    static String bold(String text) {
        return text.contains("[[") ? MARKED.matcher(text.replace("**", "")).replaceAll("**$1**") : text;
    }

    /**
     * @param marked the model marks names in this answer; if it does not, the ones that cannot be taken for another word
     *               are found
     */
    static Text read(String text, Collection<Person> people, boolean marked) {
        var names = new ArrayList<Name>();
        var result = new StringBuilder();
        var matcher = MARKED.matcher(text);
        int last = 0;
        while (matcher.find()) {
            result.append(text, last, matcher.start());
            int start = result.length();
            result.append(matcher.group(1));
            names.add(new Name(start, result.length(), find(matcher.group(1), people)));
            last = matcher.end();
        }
        result.append(text, last, text.length());
        findUnmarked(result.toString(), people, marked, names);
        return new Text(result.toString(), names);
    }

    /** A small model forgets the marks. */
    private static void findUnmarked(String text, Collection<Person> people, boolean marked, List<Name> names) {
        // "Ann #2" before "Ann"
        var longestFirst = new ArrayList<>(people);
        longestFirst.sort((a, b) -> Integer.compare(b.name.length(), a.name.length()));
        if (!marked) {
            for (var person : longestFirst) {
                if (person.name.length() >= MIN_UNMARKED) {
                    findExact(text, person, names);
                }
            }
        }
        for (var person : longestFirst) {
            if (person.author) {
                findAuthor(text, person, marked, names);
            }
        }
        names.sort((a, b) -> Integer.compare(a.start, b.start));
    }

    private static void findExact(String text, Person person, List<Name> names) {
        var name = person.name;
        for (int from = text.indexOf(name); from >= 0; from = text.indexOf(name, from + 1)) {
            int end = from + name.length();
            boolean inside = from > 0 && isWord(text.charAt(from - 1)) && isWord(name.charAt(0)) || end < text.length() && isWord(text.charAt(end)) && isWord(name.charAt(name.length() - 1));
            if (!inside) {
                add(from, end, person, names);
            }
        }
    }

    /** The messages of this person are told about: it is the name even if it is short, has an ending or is without the surname. */
    private static void findAuthor(String text, Person person, boolean marked, List<Name> names) {
        var said = WORD.matcher(text);
        var name = WORD.matcher(person.name);
        if (!name.find() || person.name.indexOf('«') >= 0) {
            return;
        }
        var first = name.group();
        // one letter can be a word, or the letter of a list
        if (first.length() < 2 && (marked || Character.UnicodeBlock.of(first.charAt(0)) == Character.UnicodeBlock.CYRILLIC || "AI".contains(first.toUpperCase(Locale.ROOT)))) {
            return;
        }
        while (said.find()) {
            if (!isForm(said.group(), first)) {
                continue;
            }
            int end = said.end();
            // the rest of the name, as much as is there
            var rest = WORD.matcher(person.name);
            rest.region(name.end(), person.name.length());
            var next = WORD.matcher(text);
            next.region(end, text.length());
            while (rest.find() && next.find() && text.substring(end, next.start()).isBlank() && isForm(next.group(), rest.group())) {
                end = next.end();
            }
            add(said.start(), end, person, names);
        }
    }

    /** Maybe with an ending. */
    private static boolean isForm(String said, String name) {
        if (said.equals(name)) {
            return true;
        }
        if (name.length() < 3 || !Character.isUpperCase(said.codePointAt(0)) || !Character.isLetter(name.charAt(name.length() - 1))) {
            return false;
        }
        int more = said.length() - name.length();
        return said.startsWith(name) ? more <= MAX_ENDING : said.startsWith(name.substring(0, name.length() - 1)) && more >= 0 && more <= (name.length() > 4 ? 1 : 0);
    }

    private static void add(int start, int end, Person person, List<Name> names) {
        if (names.stream().noneMatch(other -> other.start < end && other.end > start)) {
            names.add(new Name(start, end, person.id));
        }
    }

    private static boolean isWord(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '@';
    }

    /** Whose name it is, 0 if nobody has a similar one or if two people have. */
    static long find(String name, Collection<Person> people) {
        var words = getWords(name);
        long found = 0;
        int best = 0;
        for (var person : people) {
            int score = person.name.trim().equalsIgnoreCase(name) ? Integer.MAX_VALUE : compare(words, getWords(person.name));
            if (score > best) {
                best = score;
                found = person.id;
            } else if (score == best && score > 0 && found != person.id) {
                found = 0;
            }
        }
        return found;
    }

    /** How many letters of the beginnings of the words are equal, 0 for different names. A model leaves out a surname, or an emoji. */
    private static int compare(String[] said, String[] name) {
        if (said.length == 0 || said.length > name.length) {
            return 0;
        }
        int score = 0;
        for (int i = 0; i < said.length; i++) {
            int length = Math.min(said[i].length(), name[i].length());
            int equal = 0;
            while (equal < length && said[i].charAt(equal) == name[i].charAt(equal)) {
                equal++;
            }
            int longer = Math.max(said[i].length(), name[i].length());
            // the number of a person has no endings
            boolean same = equal == longer || equal >= 2 && longer - equal <= MAX_ENDING && !Character.isDigit(name[i].charAt(0));
            if (!same) {
                return 0;
            }
            score += equal * 2 + (equal == longer ? 1 : 0);
        }
        return score * 2 + (said.length == name.length ? 1 : 0);
    }

    private static String[] getWords(String name) {
        var words = name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}#]+", " ").trim();
        return words.isEmpty() ? new String[0] : words.split(" ");
    }

    // --- names for a prompt ---

    /** There is something to call the person by: some names consist of blanks or signs only. */
    static boolean isReadable(String name) {
        return name != null && name.codePoints().anyMatch(c -> Character.isLetterOrDigit(c) && !isBlank(c));
    }

    /** Letters that look like nothing. */
    private static boolean isBlank(int c) {
        return c == 0x115F || c == 0x1160 || c == 0x3164 || c == 0xFFA0;
    }

    /** What is left of a name without letters, for example an emoji; empty if nothing can be seen. */
    static String getSigns(String name) {
        var result = new StringBuilder();
        SummaryPrompt.withoutHidden(name).codePoints().filter(c -> !isBlank(c) && c != 0x2800 && !Character.isWhitespace(c) && !Character.isSpaceChar(c) && !Character.isISOControl(c)).forEach(result::appendCodePoint);
        return result.toString();
    }

    /** With usual letters instead of the ones that only look like them, without brackets and emoji. */
    static String clean(String name) {
        // the signs in quotes tell apart the people without a name
        var letters = name.indexOf('«') >= 0 ? "" : EMOJI.matcher(name).replaceAll(" ").replaceAll("\\s{2,}", " ").trim();
        if (isReadable(letters)) {
            // a model leaves them out or describes them
            name = letters;
        }
        return Normalizer.normalize(name, Normalizer.Form.NFKC).replace('[', '(').replace(']', ')').replace('{', '(').replace('}', ')').trim();
    }
}

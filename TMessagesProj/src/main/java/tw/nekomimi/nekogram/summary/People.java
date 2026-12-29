package tw.nekomimi.nekogram.summary;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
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

    /**
     * @param id    0 if it is not clear who it is
     * @param maybe all the people it can be if two of them have this name
     */
    record Name(int start, int end, long id, List<Long> maybe) {

        Name(int start, int end, long id) {
            this(start, end, id, id == 0 ? List.of() : List.of(id));
        }
    }

    record Text(String text, List<Name> names) {
    }

    private static final Pattern MARKED = Pattern.compile("\\[\\[\\s*([^\\[\\]\\s][^\\[\\]\\n]{0,79}?)\\s*]]");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_@#]+(?:(?<=[\\u0400-\\u04FF])['’ʼ][\\u0400-\\u04FF]+)*");
    private static final Pattern EMOJI = Pattern.compile("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}\\x{20E3}\\x{E0020}-\\x{E007F}]+");
    // an ending changes with the grammatical case: Степан – Степана, Olena – Olenu
    private static final int MAX_ENDING = 3;
    private static final Pattern CYRILLIC = Pattern.compile("[\\u0400-\\u04FF']+");
    // of the words of a title, in Ukrainian and in Russian
    private static final Pattern ENDING = Pattern.compile("|[аяоеєиіїуюьйыё]|[оеєую]ю|[ыи]е|[ая]я|[оеєаяиіїюыё]м|[аяиіїы]х|[аяиіїы]ми|[іїое]в|[еоі]й|ої|[оеє]ві|(?:о|ьо|е)(?:го|му)");
    private static final Pattern ADJECTIVE = Pattern.compile("..+(?:[иіы]й|[ая]я|[оеиы]е)");
    private static final String VOWELS = "аяоеєиіїуюьйыё";
    // the vowel of the last syllable is another one in the other cases, or is not there
    private static final Pattern CHANGED_VOWEL = Pattern.compile("(.+)([іїоеё])([^аяоеєиіїуюьйыё])ь?");
    // "у Харкові сьогодні", "Погода в"
    private static final Pattern WEAK = Pattern.compile("\\p{Ll}{1,3}|сьогодні|зараз|тепер|сегодня|сейчас|теперь");
    // of a first name, by its last letter
    private static final Pattern OF_A = Pattern.compile("[иіїыеуо]|о[юй]");
    private static final Pattern OF_HISSING = Pattern.compile("[иіїыеуо]|[ое][юй]");
    private static final Pattern OF_YA = Pattern.compile("[иіїеєюьо]|[еєё][юй]");
    private static final Pattern OF_O = Pattern.compile("[ауіе]|ом|ові");
    private static final Pattern OF_SOFT = Pattern.compile("[яюїіеєи]|[еєё]м|[еє]ві");
    private static final Pattern OF_HARD = Pattern.compile("[ауеіюя]|[оеє]м|[оеє]ві");
    // a title is often a name and then what it is about: "УНІАН - новини"
    private static final Pattern SEPARATOR = Pattern.compile("\\s+[-–—/•·]+\\s+|\\s*[|:]\\s*");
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
        findAuthors(text, longestFirst, marked, names);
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

    /**
     * A name by its words. A title of a channel consists of usual words, which have more forms than names of people.
     *
     * @param shortest how many of the words are a name without the rest
     */
    private record Parts(Person person, boolean isTitle, List<String> words, List<String> between, int shortest) {

        static Parts of(Person person) {
            var words = new ArrayList<String>();
            var between = new ArrayList<String>();
            var word = WORD.matcher(person.name);
            int shortest = 0;
            for (int end = 0; word.find(); end = word.end()) {
                if (!words.isEmpty()) {
                    between.add(person.name.substring(end, word.start()));
                    if (shortest == 0 && SEPARATOR.matcher(between.get(between.size() - 1)).matches()) {
                        shortest = words.size();
                    }
                }
                words.add(normalize(word.group()));
            }
            return new Parts(person, person.id < 0, words, between, shortest == 0 ? words.size() : shortest);
        }
    }

    /** What is said of a name. */
    private record Said(int end, int score) {
    }

    /**
     * The messages of these people are told about: it is a name even if it is short, has an ending or is without the
     * surname.
     */
    private static void findAuthors(String text, Collection<Person> people, boolean marked, List<Name> names) {
        var authors = new ArrayList<Parts>();
        for (var person : people) {
            if (person.author && person.name.indexOf('«') < 0) {
                var parts = Parts.of(person);
                // one letter can be a word, or the letter of a list
                if (!parts.words.isEmpty() && (parts.words.get(0).length() > 1 || !marked && !isLetterOfList(parts.words.get(0)))) {
                    authors.add(parts);
                }
            }
        }
        var word = WORD.matcher(text);
        for (int from = 0; word.find(from); ) {
            int start = word.start();
            from = word.end();
            if (isTaken(start, from, names)) {
                continue;
            }
            Said best = null;
            var found = new ArrayList<Long>();
            for (var author : authors) {
                var said = author.isTitle ? findTitle(text, start, from, author, names) : findPerson(text, start, from, author, authors, names);
                if (said != null && (best == null || said.score > best.score)) {
                    best = said;
                    found.clear();
                }
                if (said != null && said.score == best.score && !found.contains(author.person.id)) {
                    found.add(author.person.id);
                }
            }
            if (best != null) {
                names.add(new Name(start, best.end, found.size() == 1 ? found.get(0) : 0, found));
                from = best.end;
            }
        }
    }

    private static boolean isLetterOfList(String letter) {
        return Character.UnicodeBlock.of(letter.charAt(0)) == Character.UnicodeBlock.CYRILLIC || "AI".contains(letter.toUpperCase(Locale.ROOT));
    }

    private static Said findPerson(String text, int start, int end, Parts author, List<Parts> authors, List<Name> names) {
        int fit = getFit(normalize(text.substring(start, end)), author.words.get(0));
        if (fit == 0) {
            return null;
        }
        int count = 1;
        var next = WORD.matcher(text);
        while (count < author.words.size() && isNext(text, end, next, author.between.get(count - 1), names)) {
            var said = normalize(next.group());
            var name = author.words.get(count);
            if (!said.equals(name)) {
                // "Олена Іванова" is told about, and then a man with the name Іван: "Олена Івану"
                boolean another = fit == 3 && authors.stream().anyMatch(other -> other != author && !other.isTitle && getFit(said, other.words.get(0)) > 1);
                if (another || !isForm(said, name, Character.isLowerCase(name.codePointAt(0)))) {
                    break;
                }
            }
            end = next.end();
            count++;
        }
        return new Said(end, getScore(fit, count, author));
    }

    private static Said findTitle(String text, int start, int end, Parts author, List<Name> names) {
        var said = normalize(text.substring(start, end));
        var first = author.words.get(0);
        boolean quoted = start > 0 && "«\"“„".indexOf(text.charAt(start - 1)) >= 0;
        boolean exact = said.equals(first);
        boolean same = said.equalsIgnoreCase(first);
        boolean upper = Character.isUpperCase(said.codePointAt(0));
        if (!exact && !(upper || quoted) || !same && !isForm(said, first, true) && (!upper || getFit(said, first) == 0)) {
            return null;
        }
        int count = 1;
        int matched = 1;
        var next = WORD.matcher(text);
        for (int last = end; matched < author.words.size() && isNext(text, last, next, author.between.get(matched - 1), names); last = next.end()) {
            var word = normalize(next.group());
            if (!isForm(word, author.words.get(matched), true)) {
                break;
            }
            matched++;
            // "Погода в суботу" is not about "Погода в Києві"
            if (matched == author.words.size() && same || !WEAK.matcher(word).matches()) {
                end = next.end();
                count = matched;
            }
        }
        boolean closed = quoted && end < text.length() && "»\"”“".indexOf(text.charAt(end)) >= 0;
        // the first word can be about anything: "Українська делегація", and so can one word with an ending: "у Києві"
        boolean sure = closed || count > 1 || (author.shortest == 1 ? exact || upper && getFit(said, first) > 0 : exact && isAbbreviation(said));
        return sure ? new Said(end, getScore(same ? 3 : 2, count, author)) : null;
    }

    /** How well the first word fits comes first: "Вікторія" is not Віктор, but "Олександра Ткача" is Олександр Ткач and not Олександра. */
    private static int getScore(int fit, int count, Parts author) {
        return (count > 1 && fit > 1 ? fit + 2 : fit) * 1000 + count * 2 + (count == author.words.size() ? 1 : 0);
    }

    private static boolean isAbbreviation(String word) {
        return word.length() > 1 && word.codePoints().allMatch(Character::isUpperCase);
    }

    /** Whether another word of the same name can stand after "end"; "next" has found it. */
    private static boolean isNext(String text, int end, Matcher next, String between, List<Name> names) {
        if (!next.find(end)) {
            return false;
        }
        var signs = text.substring(end, next.start());
        return (signs.trim().isEmpty() && signs.indexOf('\n') < 0 || signs.equals(between)) && !isTaken(next.start(), next.end(), names);
    }

    /** With one kind of the apostrophe. */
    private static String normalize(String word) {
        return word.replace('’', '\'').replace('ʼ', '\'');
    }

    /** How well a word fits the first name of a person: 3 it is the same, 2 with a usual ending, 1 with any, 0 not at all. */
    private static int getFit(String said, String name) {
        if (said.equals(name)) {
            return 3;
        }
        if (name.length() < 3 || said.length() < 2 || said.charAt(0) != name.charAt(0) || !Character.isUpperCase(said.codePointAt(0)) || !Character.isLetter(name.charAt(name.length() - 1))) {
            return 0;
        }
        if (CYRILLIC.matcher(name).matches() && isFormOfName(said, name)) {
            return 2;
        }
        int more = said.length() - name.length();
        boolean any = said.startsWith(name) ? more <= MAX_ENDING : said.startsWith(name.substring(0, name.length() - 1)) && more >= 0 && more <= (name.length() > 4 ? 1 : 0);
        return any ? 1 : 0;
    }

    /** Only the endings of one person: "Людей" and "Над" are not about Люда and Надя. */
    private static boolean isFormOfName(String said, String name) {
        int length = name.length();
        var stem = name.substring(0, length - 1);
        return switch (name.charAt(length - 1)) {
            case 'а' -> hasEnding(said, stem, "шжчщц".indexOf(name.charAt(length - 2)) >= 0 ? OF_HISSING : OF_A);
            case 'я' -> hasEnding(said, stem, OF_YA);
            case 'о' -> hasEnding(said, stem, OF_O);
            case 'й', 'ь' -> hasEnding(said, stem, OF_SOFT);
            default -> VOWELS.indexOf(name.charAt(length - 1)) < 0 && (hasEnding(said, name, OF_HARD)
                    // Павел – Павла, Федір – Федора
                    || length > 4 && (name.endsWith("ел") && hasEnding(said, name.substring(0, length - 2) + "л", OF_HARD) || name.endsWith("ір") && hasEnding(said, name.substring(0, length - 2) + "ор", OF_HARD)));
        };
    }

    /** The same word of a title in another case: "правда" – "правди", "Перший" – "Першого", "Вечір" – "Вечора", "ранок" – "ранку". */
    private static boolean isForm(String said, String name, boolean anyCase) {
        if (!CYRILLIC.matcher(name).matches()) {
            return anyCase && said.equalsIgnoreCase(name) || getFit(said, name) > 0;
        }
        if (anyCase) {
            said = said.toLowerCase(Locale.ROOT);
            name = name.toLowerCase(Locale.ROOT);
        }
        if (said.equals(name)) {
            return true;
        }
        int length = name.length();
        if (length < 3 || said.charAt(0) != name.charAt(0)) {
            return false;
        }
        if (hasEnding(said, name, ENDING) || VOWELS.indexOf(name.charAt(length - 1)) >= 0 && hasEnding(said, name.substring(0, length - 1), ENDING)
                || ADJECTIVE.matcher(name).matches() && hasEnding(said, name.substring(0, length - 2), ENDING)) {
            return true;
        }
        var changed = CHANGED_VOWEL.matcher(name);
        if (!changed.matches()) {
            return false;
        }
        var begin = changed.group(1);
        var end = changed.group(3);
        return switch (changed.group(2)) {
            case "і" -> hasEnding(said, begin + "о" + end, ENDING) || hasEnding(said, begin + "е" + end, ENDING);
            case "ї" -> hasEnding(said, begin + "є" + end, ENDING);
            // "ранок", "день"
            default -> hasEnding(said, begin + end, ENDING);
        };
    }

    private static boolean hasEnding(String said, String stem, Pattern ending) {
        return stem.length() > 1 && said.startsWith(stem) && ending.matcher(said.substring(stem.length())).matches();
    }

    private static void add(int start, int end, Person person, List<Name> names) {
        if (!isTaken(start, end, names)) {
            names.add(new Name(start, end, person.id));
        }
    }

    private static boolean isTaken(int start, int end, List<Name> names) {
        return names.stream().anyMatch(other -> other.start < end && other.end > start);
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

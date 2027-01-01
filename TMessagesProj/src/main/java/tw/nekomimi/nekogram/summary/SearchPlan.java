package tw.nekomimi.nekogram.summary;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * What to look for in a chat to answer a question about it. A chat is too long to be read as a whole, and the search of
 * Telegram finds words and not a meaning: so a model names the words, the people and the days at first.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (SearchPlanTest).
 */
final class SearchPlan {

    static final int MAX_WORDS = 8;
    /** More of them find more of the same, and every one is a search of its own. */
    static final int MAX_LANGUAGES = 3;
    private static final int MAX_PEOPLE = 3;
    // for the days around a message, with one language and with several
    private static final int MAX_CHANNEL_WORDS = 4;
    private static final int MAX_CHANNEL_WORDS_LANGUAGES = 6;
    private static final int MAX_PAST = 2;
    private static final int MAX_WORD_CHARS = 48;
    private static final int MAX_NAMES = 40;
    private static final int MAX_LINE_CHARS = 160;
    private static final int HOUR = 60 * 60;
    private static final int DAY = 24 * HOUR;
    // each of them is a search of its own for every word
    private static final int MAX_TIMES = 4;
    // with several times as many searches as this, whatever the words are
    static final int MAX_SEARCHES = 12;
    private static final int CALENDAR_WEEKS = 5;
    // what goes on now is in the shortest of them that has enough messages
    private static final int[] NOW = {3 * HOUR, 12 * HOUR, DAY, 7 * DAY};
    private static final int ENOUGH_NOW = 5;
    // news is told by the others at about the same time
    private static final int DAYS_AROUND = 3;
    private static final int SOON = 6 * HOUR;
    // messages of one conversation
    private static final int GAP_IDS = 8;
    private static final int GAP_SECONDS = 10 * 60;
    // a message next to a found one matters as much as the third one after it
    private static final int FURTHER = 3;

    private static final String NOTHING_TO_FIND = "If there is nothing that news channels would write about, such as a joke, a greeting or something that only the people of this chat know: -\n";

    private static final Pattern FIELD = Pattern.compile("(?im)^[^\\p{L}\\n]*(WORDS|CHANNELS|GROUPS|PAST|FROM|AFTER|BEFORE|DAYS|LATEST)\\b[^\\p{L}\\p{N}\\n:=-]*(?:[:=]|\\s[-–—](?:\\s|$))");
    // the model has said so, and has not only forgotten it
    private static final Pattern NO_WORDS = Pattern.compile("(?iu)\\W*(?:[-–—]|none|nothing|n/a)\\W*");
    private static final Pattern MARKUP = Pattern.compile("^[\\s*_`\"'«“]+|[\\s*_`\"'»”]+$");
    private static final Pattern POINT = Pattern.compile("^\\s*(?:\\d{1,2}[.)]|[-•*])\\s+");
    private static final Pattern SEPARATOR = Pattern.compile("[;,\\n]");
    private static final Pattern NUMBER_OF_LIST = Pattern.compile("^\\s*\\d{1,2}[.)]\\s*");
    private static final Pattern FIRST_WORD = Pattern.compile("[\\p{L}\\p{N}][^\\s]*");
    private static final Pattern TIME = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})(?:[ T]+(\\d{1,2}:\\d{2}))?");
    private static final Pattern LATEST = Pattern.compile("(?iu)\\b(new|news|latest|last|now)\\b|нов(ого|ин)|останн|зараз|последн|сейчас");
    private static final Pattern RIGHT_NOW = Pattern.compile("(?iu)(?<!\\p{L})(now|currently|at the moment|зараз|щойно|наразі|цієї миті|сейчас|только что|в данный момент)(?!\\p{L})");
    // "now" with a length of its own
    private static final Pattern LENGTH = Pattern.compile("(?iu)\\d{1,2}:\\d{2}|\\d+[\\s-]*(год|хв|час|мин|hour|hr|min)|годин|хвилин|(?<!\\p{L})(hour|minute|часа|часов|минут)|полчаса");
    private static final Pattern TODAY = Pattern.compile("(?iu)сьогодн|сегодня|(?<!\\p{L})(today|tonight)(?!\\p{L})");

    /** One or two words each, the most telling ones first. */
    final List<String> words = new ArrayList<>();
    /** What to look for in the other channels, see {@link PostsAbout}; null if the model has not said anything about it. */
    List<String> channels;
    /** Finds nothing but the subject among the posts of many years: for a story that goes on for a long time. */
    final List<String> past = new ArrayList<>();
    /** Whose messages are asked about. */
    final List<String> people = new ArrayList<>();
    /** Single words for the groups, see {@link GroupSearch}. */
    final List<String> groups = new ArrayList<>();
    /** The question names nothing to look for, "what is going on": the newest posts are read then, see {@link NewestPosts}. */
    boolean everything;
    /** The question is about what is new. */
    boolean latest;
    /** It is about what goes on at this moment, see {@link #narrow}. */
    boolean now;
    // the word itself is in the question
    private boolean saysNow;
    private boolean saysToday;
    /** The time that is asked about, the newest part first; empty if it is not limited. */
    private List<Range> times = Collections.emptyList();
    // before narrow
    private List<Range> asked = times;
    // what the question itself tells, without what the user has chosen
    private List<Range> told = times;
    // nobody has named the time, see limitTo
    private boolean limited;

    /**
     * A part of the time.
     *
     * @param after  the first second, 0 without a limit
     * @param before the first second after it, 0 without a limit
     */
    record Range(int after, int before) {

        boolean contains(int date) {
            return date >= after && (before == 0 || date < before);
        }
    }

    /**
     * What time the answer is about, for the user and for the model.
     *
     * @param now the question is about what goes on at this moment
     */
    record Time(List<Range> ranges, boolean now) {
    }

    /** The parts of the time to search in, one without limits if the question names none. */
    List<Range> getTimes() {
        return times.isEmpty() ? Collections.singletonList(new Range(0, 0)) : times;
    }

    /** The same for the groups: an advice is not old after a few hours, so "now" does not make the time short there. */
    List<Range> getGroupTimes() {
        return asked.isEmpty() ? Collections.singletonList(new Range(0, 0)) : asked;
    }

    boolean isTimed() {
        return !times.isEmpty();
    }

    boolean contains(int date) {
        if (times.isEmpty()) {
            return true;
        }
        for (var time : times) {
            if (time.contains(date)) {
                return true;
            }
        }
        return false;
    }

    /** Null if the question names no time. */
    Time getTime() {
        return times.isEmpty() ? null : new Time(times, now);
    }

    /** The next question can go on with this one: null if the question itself names no time, whatever the user has chosen. */
    Time getToldTime() {
        return now ? new Time(times, true) : told.isEmpty() ? null : new Time(told, false);
    }

    /** As many words as can be searched for: every part of the time takes a search for each of them. */
    int getMaxWords(int max) {
        return Math.min(max, MAX_SEARCHES / getTimes().size());
    }

    /** For all the channels: every language needs some. @param languages how many of them there are */
    static int getMaxWords(boolean isDevice, int languages) {
        return isDevice ? (languages > 1 ? 6 : 5) : Math.min(MAX_SEARCHES, MAX_WORDS + 2 * (languages - 1));
    }

    static String system(String selfName, int maxWords) {
        return system(selfName, maxWords, false);
    }

    static String system(String selfName, int maxWords, boolean aboutMessage) {
        return system(selfName, maxWords, aboutMessage, Collections.emptyList());
    }

    /**
     * @param aboutMessage the question is about one message of the chat, {@link AiPrompts#aboutMessage} gives it
     * @param languages    in which the other channels are searched for the subject of this message, see {@link PostsAbout};
     *                     none if they are not
     */
    static String system(String selfName, int maxWords, boolean aboutMessage, List<String> languages) {
        var prompt = new StringBuilder();
        prompt.append("The user asks a question about a Telegram chat. The chat is long, so its messages are found with a search by words. ");
        if (aboutMessage) {
            prompt.append("The question is about one message of the chat, it is given before the question; the user sees it, and the messages next to it are read anyway. ");
            prompt.append("Look for what the chat tells in other places about the things that the question asks. When the question only points at them, like \"what is it\" or \"who is that\", ");
            prompt.append("take their names from the message, from the part that the user has selected at first. Never search for the whole message. ");
        }
        prompt.append("You do not answer the question: you only say what to look for. Reply with these ").append(languages.isEmpty() ? "six" : "eight").append(" lines and nothing else:\n");
        prompt.append("WORDS: up to ").append(maxWords).append(" searches separated by \";\", the most telling ones first. Each is one word, or two that stand together, as people would write them in this chat: ");
        prompt.append("the subject of the question, its synonyms and short forms, in every language of the chat, never the words that only ask. ");
        prompt.append("The search finds only the same form of a word, so give the forms that are used most, for example: проєкт; проєкту; project\n");
        if (!languages.isEmpty()) {
            prompt.append("CHANNELS: the subject is looked for in the news channels that the user reads too. Up to ").append(getMaxChannelWords(languages.size())).append(" searches for them, separated by \";\", ");
            appendPosts(prompt, languages);
            prompt.append("Look for the event or the subject itself, also when the message has other words for it, never for the name, the number or the address of a private person. ");
            prompt.append(NOTHING_TO_FIND);
            appendPast(prompt);
        }
        prompt.append("FROM: the names of the people whose own messages are needed, separated by \";\", only if the question names them; otherwise -\n");
        appendTime(prompt);
        appendLatest(prompt);
        var name = SummaryPrompt.singleLine(selfName, 64).replace('"', '\'');
        if (!name.isEmpty()) {
            prompt.append("The user is called \"").append(name).append("\" in the chat.\n");
        }
        appendGoingOn(prompt);
        return prompt.append(SummaryPrompt.protectForm("The messages, the names and the title of the chat")).toString().trim();
    }

    private static void appendGroups(StringBuilder prompt, List<String> languages) {
        // people of one town write in both
        var all = new ArrayList<>(languages);
        if (all.contains("Ukrainian") && !all.contains("Russian")) {
            all.add("Russian");
        }
        prompt.append("GROUPS: up to ").append(GroupSearch.MAX_WORDS).append(" single words separated by \";\", to look for in the group chats of the user, where people ask each other and give advice in everyday words. ");
        prompt.append("Never two words together. First the word that a question or an advice about it has most likely, like таксі for \"what taxi works now\", then its other names. ");
        prompt.append(all.size() == 1 ? "In " : "By turns in ").append(String.join(" and ", all)).append(", without words that are in any question, such as порадьте. ");
        prompt.append("If the question names nothing to look for, write GROUPS: -\n");
    }

    private static void appendTime(StringBuilder prompt) {
        prompt.append("AFTER: the first day as YYYY-MM-DD, or YYYY-MM-DD HH:MM in the time zone of the user if the question tells hours or minutes, only if the question tells when it was written or when it happened; otherwise -. ");
        prompt.append("Take the days from the calendar in the input, for \"yesterday\" or \"on Monday a week ago\" too. The time of something that is still to come is not meant: it was written before\n");
        prompt.append("BEFORE: the last day in the same form, for one whole day the same date as AFTER, and with hours the hour when the time ends; only if the question tells when the time ends; otherwise -\n");
        prompt.append("DAYS: only for several days with others between them, like \"the last Fridays\" or \"at weekends\": each day as YYYY-MM-DD, separated by \";\", the last four weeks if the question does not tell how many; otherwise -\n");
    }

    private static void appendLatest(StringBuilder prompt) {
        prompt.append("LATEST: now if the question is about what goes on at this moment; yes if it is about what is new or last and names no days; otherwise no\n");
    }

    /** How a question goes on with the one before it, see {@link AiPrompts#earlier}. */
    private static void appendGoingOn(StringBuilder prompt) {
        prompt.append("If the question only goes on with an earlier one, like \"and in Kyiv?\", take the subject and the time from there; a question about something else has nothing to do with them.\n");
    }

    static int getMaxChannelWords(int languages) {
        return languages > 1 ? MAX_CHANNEL_WORDS_LANGUAGES : MAX_CHANNEL_WORDS;
    }

    /** What a search in many channels consists of. A third word is most often the one that a post does not have, see {@link FewerWords}. */
    private static void appendPosts(StringBuilder prompt, List<String> languages) {
        prompt.append("the most telling ones first. Each is two words that both have to be in a post, never three, or one word if it is rare, such as a name. ");
        prompt.append("Most of them have the word that nearly everybody who tells about it uses, each time with another second word: the place, the kind of the place, what it was caused by, what came of it. ");
        prompt.append("One in each language does without this word, for those who call it something else. ");
        prompt.append("Write them as an author of such a post would, not as the question does: other names of the subject, synonyms, short and official forms, the place, the people. ");
        if (languages.size() == 1) {
            prompt.append("Write them in ").append(languages.get(0)).append(", only names that are usually written in other letters stay so. ");
        } else {
            // whatever is cut off, every language is there
            prompt.append("Write them in these languages by turns: ").append(String.join(", ", languages)).append(", then ").append(languages.get(0)).append(" again and so on. ");
            prompt.append("Each as those who write in this language would put it, with their spelling of the names. ");
        }
        prompt.append("No numbers written as words, others write them in another way. The search leaves most endings out, so do not repeat a word only in another form. ");
        // Telegram cuts them off as Russian ones
        boolean ukrainian = languages.contains("Ukrainian");
        boolean russian = languages.contains("Russian");
        if (ukrainian || russian) {
            prompt.append("But some forms are different words for it. ");
        }
        if (ukrainian) {
            prompt.append("In Ukrainian these are міст and мосту, Київ and Києві, Одеса and Одесі: give the one that stands next to the second word in such a post, like вибух Києві, and if it is the main word, the other one in another search. ");
        }
        if (russian) {
            prompt.append("In Russian these are only a few towns, Киев and Киеве, Харьков and Харькове: give the second ones. ");
        }
        prompt.append("For example ").append(ukrainian ? "in Ukrainian: новий міст; мосту Подолі; рух мостом; перекрили рух" : "in English: new bridge; bridge Riverside; bridge opened; traffic closed").append("\n");
    }

    private static void appendPast(StringBuilder prompt) {
        prompt.append("PAST: only if the subject goes on for months or years, like a court case, an investigation, a law or a building: one or two searches that find nothing but it ");
        prompt.append("among the posts of many years, each with at least two words or a number, one word alone is not searched for: a surname with a second word, the number of a case, the name of a firm or of a law with a word about the case; never a subject that is in the news every day; otherwise -\n");
    }

    /**
     * As {@link #system}, for the posts of all the channels of the user.
     *
     * @param languages    of the words, in English
     * @param aboutMessage see {@link #system}
     */
    static String systemForPosts(int maxWords, List<String> languages, boolean aboutMessage) {
        return systemForPosts(maxWords, languages, aboutMessage, false);
    }

    /** @param groups the groups of the user are searched too */
    static String systemForPosts(int maxWords, List<String> languages, boolean aboutMessage, boolean groups) {
        var prompt = new StringBuilder();
        prompt.append("The user looks for posts in the Telegram channels that they read, there are many of them. The posts are found with a search by words. ");
        if (aboutMessage) {
            prompt.append("The question is about one Telegram message, it is given before the question: what other channels write about the things that the question asks is needed for the answer. ");
            prompt.append("When the question only points at the message, like \"what is it\", look for the event or the subject of the message, from the part that the user has selected at first. ");
            prompt.append("Never search for the whole message, nor for the name, the number or the address of a private person. ");
        }
        prompt.append("You do not answer the question: you only say what to look for. Reply with these ").append(aboutMessage || groups ? "six" : "five").append(" lines and nothing else:\n");
        prompt.append("WORDS: up to ").append(maxWords).append(" searches separated by \";\", ");
        appendPosts(prompt, languages);
        if (aboutMessage) {
            prompt.append(NOTHING_TO_FIND);
            appendPast(prompt);
        } else {
            prompt.append("A question about any thing, service, rule, person or place has searches, also if posts may not answer it: \"where to order a pizza\" is about pizza and delivery. ");
            prompt.append("Write WORDS: - only if it names nothing of this kind, like \"what is going on\" or \"what is the news\": then the newest posts are read\n");
        }
        if (groups) {
            appendGroups(prompt, languages);
        }
        appendTime(prompt);
        appendLatest(prompt);
        appendGoingOn(prompt);
        return (aboutMessage ? prompt.append(SummaryPrompt.protectForm("The message and the names")) : prompt).toString().trim();
    }

    /**
     * As {@link #user}.
     *
     * @param town        see {@link AiPrompts#town}
     * @param triedGroups the words that have been looked for in the groups
     */
    static String userForPosts(long now, TimeZone timeZone, String town, String earlier, String question, Collection<String> tried, Collection<String> triedGroups) {
        var prompt = new StringBuilder(AiPrompts.today(now, timeZone)).append(calendar(now, timeZone)).append(TimeZones.describeQuestion(question, now, timeZone)).append(AiPrompts.town(town)).append(earlier);
        appendTried(prompt, tried);
        if (!triedGroups.isEmpty()) {
            prompt.append("=== The groups have been searched for these words, give other ones for GROUPS ===\n").append(String.join("; ", triedGroups)).append('\n');
        }
        return prompt.append(AiPrompts.questionTail(question).trim()).toString();
    }

    /** The dates of the last weeks by the days of the week: a model finds "the last Fridays" here and does not have to count. */
    static String calendar(long now, TimeZone timeZone) {
        var day = Calendar.getInstance(timeZone, Locale.US);
        day.setTimeInMillis(now * 1000);
        // noon exists on every day, also when the clocks change
        day.set(Calendar.HOUR_OF_DAY, 12);
        var date = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        date.setTimeZone(timeZone);
        var name = new SimpleDateFormat("EEEE", Locale.US);
        name.setTimeZone(timeZone);
        var text = new StringBuilder("=== Calendar, the latest days first ===\n");
        for (int i = 0; i < 7; i++) {
            var other = (Calendar) day.clone();
            text.append(name.format(other.getTime())).append(": ");
            for (int week = 0; week < CALENDAR_WEEKS; week++) {
                text.append(week == 0 ? "" : ", ").append(date.format(other.getTime())).append(i == 0 && week == 0 ? " (today)" : "");
                other.add(Calendar.DAY_OF_MONTH, -7);
            }
            text.append('\n');
            day.add(Calendar.DAY_OF_MONTH, -1);
        }
        return text.append("=== End of the calendar ===\n").toString();
    }

    private static void appendTried(StringBuilder prompt, Collection<String> tried) {
        if (!tried.isEmpty()) {
            prompt.append("=== These searches have not found the answer, give other words ===\n").append(String.join("; ", tried)).append('\n');
        }
    }

    /**
     * @param now      in seconds
     * @param names    of the people who write in the chat
     * @param messages the latest ones: what the chat is about and in which languages
     * @param earlier  see {@link AiPrompts#earlier}, a question can go on with the one before
     * @param tried    the words that have found nothing useful, empty at first
     */
    static String user(String chat, String type, long now, TimeZone timeZone, Collection<String> names, List<String> messages, String earlier, String question, Collection<String> tried) {
        var prompt = new StringBuilder("=== The chat ===\n");
        prompt.append(getLine(chat, 128)).append(" (").append(type).append(").\n").append(AiPrompts.today(now, timeZone)).append(calendar(now, timeZone)).append(TimeZones.describeQuestion(question, now, timeZone));
        if (!names.isEmpty()) {
            var shown = new ArrayList<String>();
            for (var name : names) {
                if (shown.size() < MAX_NAMES) {
                    shown.add(getLine(name, 40));
                }
            }
            prompt.append("=== Some of the people in it ===\n").append(String.join("; ", shown)).append('\n');
        }
        if (!messages.isEmpty()) {
            prompt.append("=== Its latest messages, only to know the languages ===\n");
            for (var message : messages) {
                prompt.append("- ").append(getLine(message, MAX_LINE_CHARS)).append('\n');
            }
        }
        prompt.append(earlier);
        appendTried(prompt, tried);
        return prompt.append(AiPrompts.questionTail(question).trim()).toString();
    }

    /** It cannot look like a heading of the prompt. */
    private static String getLine(String text, int maxChars) {
        return SummaryPrompt.singleLine(text, maxChars).replaceAll("={3,}", "=");
    }

    /**
     * @param names of the people who write in the chat
     * @param tried words that are not searched for again
     */
    static SearchPlan parse(String answer, String question, Collection<String> names, Collection<String> tried, TimeZone timeZone) {
        return parse(answer, question, question, names, tried, timeZone);
    }

    /** @param fallback the words of it are looked for when the model names nothing: the question, or what the question is about */
    static SearchPlan parse(String answer, String question, String fallback, Collection<String> names, Collection<String> tried, TimeZone timeZone) {
        var plan = new SearchPlan();
        if (!FIELD.matcher(answer).find()) {
            plan.readUnnamed(answer.trim(), question, fallback, names, tried);
            return plan;
        }
        // the caller takes as many as it needs
        addAll(plan.words, get(answer, "WORDS"), tried, MAX_SEARCHES);
        plan.everything = plan.words.isEmpty() && NO_WORDS.matcher(get(answer, "WORDS")).matches();
        String channels = get(answer, "CHANNELS");
        if (!channels.isEmpty()) {
            plan.channels = new ArrayList<>();
            addAll(plan.channels, channels, Collections.emptyList(), MAX_CHANNEL_WORDS_LANGUAGES);
        }
        for (var words : SEPARATOR.split(get(answer, "GROUPS"))) {
            // a message of a group seldom has two words of one search
            var word = FIRST_WORD.matcher(NUMBER_OF_LIST.matcher(words).replaceFirst(""));
            if (word.find()) {
                addAll(plan.groups, word.group(), Collections.emptyList(), GroupSearch.MAX_WORDS);
            }
        }
        addAll(plan.past, get(answer, "PAST"), Collections.emptyList(), MAX_PAST);
        // one usual word would find the posts of years about anything
        plan.past.removeIf(words -> words.indexOf(' ') < 0 && !words.matches(".*\\d.*"));
        addAll(plan.people, People.plain(get(answer, "FROM")), Collections.emptyList(), MAX_PEOPLE);
        int after = getTime(get(answer, "AFTER"), timeZone, false);
        int before = getTime(get(answer, "BEFORE"), timeZone, true);
        if (after > 0 && after == before) {
            // one day in the form for hours, or since that hour
            before = getDay(after, timeZone, 1);
        }
        if ((after > 0 || before > 0) && (after == 0 || before == 0 || after < before)) {
            plan.times = Collections.singletonList(new Range(after, before));
        }
        var days = getDays(get(answer, "DAYS"), timeZone);
        if (days.size() > 1 || !plan.isTimed()) {
            plan.times = days;
        }
        String latest = get(answer, "LATEST").toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}]+", "");
        plan.now = latest.startsWith("now");
        plan.latest = plan.now || latest.startsWith("y");
        plan.findNow(question);
        if (plan.isEmpty() && tried.isEmpty()) {
            plan.readQuestion(fallback);
        }
        return plan;
    }

    private boolean isEmpty() {
        return words.isEmpty() && people.isEmpty() && times.isEmpty() && !latest;
    }

    /** Most models take "now" for one of the words that only ask. */
    private void findNow(String question) {
        saysNow = RIGHT_NOW.matcher(question).find() && !LENGTH.matcher(question).find();
        saysToday = TODAY.matcher(question).find();
        now |= saysNow && times.isEmpty();
        latest |= now;
    }

    /** A small model often gives only the words, without the names of the fields. */
    private void readUnnamed(String answer, String question, String fallback, Collection<String> names, Collection<String> tried) {
        var line = answer.split("\n", 2)[0];
        if (line.indexOf(';') >= 0 || !line.isEmpty() && line.length() <= MAX_WORD_CHARS && line.split("\\s+").length <= 2) {
            addAll(words, line, tried, MAX_WORDS);
        }
        latest = LATEST.matcher(question).find();
        findNow(question);
        var known = new ArrayList<People.Person>();
        for (var name : names) {
            known.add(new People.Person(known.size() + 1, name, true));
        }
        for (var name : People.read(question, known, false).names()) {
            // two people can have this name
            for (long id : name.maybe()) {
                if (people.size() < MAX_PEOPLE) {
                    people.add(known.get((int) id - 1).name());
                }
            }
        }
        if (isEmpty() && tried.isEmpty()) {
            readQuestion(fallback);
        }
    }

    /** A day alone is not enough to look in all the channels. */
    void addWordsOf(String question) {
        boolean newest = latest;
        readQuestion(question);
        latest = newest;
    }

    private void readQuestion(String question) {
        for (var word : question.split("[^\\p{L}\\p{N}_'’-]+")) {
            if (word.length() > 4 && words.size() < MAX_WORDS && !contains(words, word)) {
                words.add(word);
            }
        }
        latest = words.isEmpty();
    }

    private static String get(String answer, String name) {
        var matcher = Pattern.compile("(?im)^[^\\p{L}\\n]*" + name + "\\b[^\\p{L}\\p{N}\\n:=-]*[:=-]?(.*)$").matcher(answer);
        if (!matcher.find()) {
            return "";
        }
        String value = MARKUP.matcher(matcher.group(1)).replaceAll("");
        if (!value.isEmpty()) {
            return value;
        }
        // it can stand under the name, on one line or as a list
        var lines = answer.substring(matcher.end()).split("\n");
        var list = new StringBuilder();
        int first = 1;
        while (first < lines.length && lines[first].trim().isEmpty()) {
            first++;
        }
        for (int i = first; i < lines.length && !lines[i].trim().isEmpty() && !FIELD.matcher(lines[i]).find(); i++) {
            list.append(MARKUP.matcher(POINT.matcher(lines[i]).replaceFirst("")).replaceAll("")).append('\n');
        }
        return list.toString().trim();
    }

    private static void addAll(List<String> list, String values, Collection<String> without, int max) {
        for (var value : values.split("[;,\\n]")) {
            value = value.replaceAll("^[^\\p{L}\\p{N}@#]+|[^\\p{L}\\p{N}]+$", "");
            if (!value.isEmpty() && value.length() <= MAX_WORD_CHARS && list.size() < max && !contains(list, value) && !contains(without, value)
                    && !value.equalsIgnoreCase("none") && !value.equalsIgnoreCase("no") && !value.equalsIgnoreCase("n/a")) {
                list.add(value);
            }
        }
    }

    private static boolean contains(Collection<String> list, String value) {
        for (var other : list) {
            if (other.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Only inside of the time that the user has chosen, and not in the future.
     *
     * @param from    0 without a limit
     * @param to      the first second after it, 0 without a limit
     * @param present this moment, in seconds
     */
    void limit(int from, int to, int present, TimeZone timeZone) {
        var parts = new ArrayList<Range>();
        // the model knows it without the seconds
        int minute = present - present % 60;
        for (var time : times) {
            // what is meant can be still to come, nothing has been written there
            if (time.after < present && (time.after > 0 || time.before < minute)) {
                parts.add(new Range(time.after, time.before >= minute ? 0 : time.before));
            }
        }
        int today = getDay(present, timeZone, 0);
        if (parts.size() == 1 && parts.get(0).before == 0 && (saysNow ? parts.get(0).after >= today : now && !saysToday && parts.get(0).after == today)) {
            // "now" is not the whole day, whatever the model makes of it
            parts.clear();
            now = latest = true;
        }
        now &= to == 0 && parts.isEmpty();
        told = parts;
        if (from > 0 || to > 0) {
            var chosen = new ArrayList<Range>();
            for (var part : parts) {
                var both = new Range(Math.max(part.after, from), part.before == 0 ? to : to == 0 ? part.before : Math.min(part.before, to));
                if (both.before == 0 || both.after < both.before) {
                    chosen.add(both);
                }
            }
            // the question is about another time, the choice is newer
            parts = chosen.isEmpty() ? new ArrayList<>(Collections.singletonList(new Range(from, to))) : chosen;
        }
        times = asked = parts.size() == 1 && parts.get(0).after <= 0 && parts.get(0).before == 0 ? Collections.emptyList() : parts;
    }

    /** Of the newest posts nobody needs the old ones, if the question tells no time. @param length in seconds */
    void limitTo(int length, int present) {
        if (times.isEmpty() && !now) {
            times = asked = Collections.singletonList(new Range(present - length, 0));
            limited = true;
        }
    }

    /** The newest posts have not answered the question, so that older ones are read too. @param length see {@link #limitTo} */
    void limitAgain(int length, int present) {
        if (limited) {
            asked = Collections.emptyList();
        }
        // not the last hours that "now" has been narrowed to
        times = asked;
        limitTo(length, present);
    }

    /** The time that the question names does not count: the user has chosen another one for it. */
    void ignoreTime() {
        times = asked = told = Collections.emptyList();
        // with nothing else to look for
        latest |= words.isEmpty() && people.isEmpty();
        now = saysNow = false;
    }

    /** As in the round before: other words are looked for, and not another time. */
    void takeTime(SearchPlan last) {
        times = asked = last.asked;
        told = last.told;
        latest = last.latest;
        now = last.now;
        // "-" means that there are no other words: nobody asks again about a question that names nothing
        everything = false;
        // the chat has been searched in vain, and the other channels not yet
        if (last.channels != null) {
            channels = last.channels;
            past.clear();
            past.addAll(last.past);
        }
    }

    /**
     * How long ago "now" has begun: the shortest time with enough messages in it, so that what is over is not told as
     * the latest news.
     *
     * @param dates of the messages that are found
     * @param last  what this has given in the round before, now it is longer; 0 at first
     * @return in seconds, 0 if there is nothing for a long time
     */
    static int getNow(Collection<Integer> dates, int present, int last) {
        int longest = 0;
        for (int length : NOW) {
            if (length <= last) {
                continue;
            }
            int count = 0;
            for (int date : dates) {
                count += date >= present - length ? 1 : 0;
            }
            if (count >= ENOUGH_NOW) {
                return length;
            }
            longest = count > 0 ? length : 0;
        }
        return longest;
    }

    /** @param length see {@link #getNow} */
    void narrow(int length, int present) {
        times = length <= 0 ? asked : Collections.singletonList(new Range(Math.max(asked.isEmpty() ? 0 : asked.get(0).after, present - length), 0));
    }

    // --- the posts of other channels about a message ---

    /**
     * When the others write about the same news: some days before the message and after it. Two parts, because the
     * newest posts are found first: the ones right after the message would be lost among those of the next days.
     *
     * @param latest the question is about what is new: up to this moment then
     */
    static List<Range> getDaysAround(int date, int present, boolean latest, TimeZone timeZone) {
        int first = getDay(date, timeZone, -DAYS_AROUND);
        int middle = date + SOON;
        int last = getDay(date, timeZone, DAYS_AROUND + 1);
        if (middle >= present) {
            return Collections.singletonList(new Range(first, 0));
        }
        return List.of(new Range(first, middle), new Range(middle, latest || last > present ? 0 : last));
    }

    /** All the other time. @param around see {@link #getDaysAround} */
    static List<Range> getOtherTime(List<Range> around) {
        var ranges = new ArrayList<Range>();
        ranges.add(new Range(0, around.get(0).after));
        int last = around.get(around.size() - 1).before;
        if (last > 0) {
            ranges.add(new Range(last, 0));
        }
        return ranges;
    }

    /** To tell them: parts that follow each other are one. */
    static List<Range> join(List<Range> ranges) {
        var joined = new ArrayList<Range>();
        for (var range : ranges) {
            var last = joined.isEmpty() ? null : joined.get(joined.size() - 1);
            if (last != null && last.before > 0 && last.before == range.after) {
                joined.set(joined.size() - 1, new Range(last.after, range.before));
            } else {
                joined.add(range);
            }
        }
        return joined;
    }

    /**
     * Some of a long story: its beginning, its end and the best one of each part between them, so that no time is without
     * any if there is something.
     *
     * @param sorted the best ones first
     * @return the oldest first
     */
    static <T> List<T> acrossTime(List<T> sorted, ToIntFunction<T> date, int count) {
        if (sorted.size() > count && count < 3) {
            return new ArrayList<>(sorted.subList(0, Math.max(0, count)));
        }
        // the places in the list, by the time
        var places = new ArrayList<Integer>();
        for (int i = 0; i < sorted.size(); i++) {
            places.add(i);
        }
        Collections.sort(places, (a, b) -> Integer.compare(date.applyAsInt(sorted.get(a)), date.applyAsInt(sorted.get(b))));
        var chosen = new ArrayList<T>();
        if (sorted.size() <= count) {
            for (int place : places) {
                chosen.add(sorted.get(place));
            }
            return chosen;
        }
        chosen.add(sorted.get(places.get(0)));
        var between = places.subList(1, places.size() - 1);
        int parts = count - 2;
        for (int part = 0; part < parts; part++) {
            // a lower place is a better one
            chosen.add(sorted.get(Collections.min(between.subList(part * between.size() / parts, (part + 1) * between.size() / parts))));
        }
        chosen.add(sorted.get(places.get(places.size() - 1)));
        return chosen;
    }

    /** The first second of a day. */
    private static int getDay(long date, TimeZone timeZone, int further) {
        var day = Calendar.getInstance(timeZone, Locale.US);
        day.setTimeInMillis(date * 1000);
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        day.add(Calendar.DAY_OF_MONTH, further);
        return (int) (day.getTimeInMillis() / 1000);
    }

    /** Separate days, the ones that follow each other are one part. */
    private static List<Range> getDays(String value, TimeZone timeZone) {
        var starts = new TreeSet<Integer>(Collections.reverseOrder());
        var matcher = TIME.matcher(value);
        while (matcher.find()) {
            int start = getTime(matcher.group(1), timeZone, false);
            if (start > 0) {
                starts.add(getDay(start, timeZone, 0));
            }
        }
        var ranges = new ArrayList<Range>();
        for (int start : starts) {
            int end = getDay(start, timeZone, 1);
            int last = ranges.size() - 1;
            if (last >= 0 && ranges.get(last).after == end) {
                ranges.set(last, new Range(start, ranges.get(last).before));
            } else if (ranges.size() < MAX_TIMES) {
                ranges.add(new Range(start, end));
            } else {
                break;
            }
        }
        return ranges;
    }

    /** @param end the moment after it: a day without an hour is a whole one */
    private static int getTime(String value, TimeZone timeZone, boolean end) {
        var matcher = TIME.matcher(value);
        if (!matcher.find()) {
            return 0;
        }
        boolean exact = matcher.group(2) != null;
        try {
            var format = new SimpleDateFormat(exact ? "yyyy-MM-dd HH:mm" : "yyyy-MM-dd", Locale.US);
            format.setTimeZone(timeZone);
            format.setLenient(false);
            long time = format.parse(exact ? matcher.group(1) + " " + matcher.group(2) : matcher.group(1)).getTime() / 1000;
            if (time <= 0 || time >= Integer.MAX_VALUE - DAY) {
                return 0;
            }
            if (!end) {
                return (int) time;
            }
            // the last minute of a day is the end of it
            return !exact ? getDay(time, timeZone, 1) : (int) time + ("23:59".equals(matcher.group(2)) ? 60 : 0);
        } catch (ParseException e) {
            return 0;
        }
    }

    // --- what has been found ---

    /** @param score how many searches have found it */
    record Hit(int id, int date, int score) {
    }

    /** Found messages that stand together, they are read with the ones around them. */
    record Cluster(int from, int to, int score) {
    }

    /** The best ones: found by the most searches, then the newest ones. */
    static List<Hit> choose(Collection<Hit> hits, int max) {
        return choose(hits, max, Collections.emptyList());
    }

    /** @param times see {@link #share} */
    static List<Hit> choose(Collection<Hit> hits, int max, List<Range> times) {
        var sorted = new ArrayList<>(hits);
        Collections.sort(sorted, (a, b) -> a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(b.id, a.id));
        return new ArrayList<>(share(sorted, Hit::date, times).subList(0, Math.min(max, sorted.size())));
    }

    /**
     * There is no room for all that is found, and every part of the time gets some of it: they take turns, each with
     * its best ones first. What belongs to none of them is needed in any case.
     *
     * @param sorted the best ones first
     * @param times  the one that is there twice has two turns, see {@link TimeParts#getTurns}
     */
    static <T> List<T> share(List<T> sorted, ToIntFunction<T> date, List<Range> times) {
        if (times.size() < 2) {
            return sorted;
        }
        var parts = new HashMap<Range, ArrayDeque<T>>();
        for (var time : times) {
            parts.put(time, new ArrayDeque<>());
        }
        var shared = new ArrayList<T>();
        for (var one : sorted) {
            int part = 0;
            while (part < times.size() && !times.get(part).contains(date.applyAsInt(one))) {
                part++;
            }
            if (part < times.size()) {
                parts.get(times.get(part)).add(one);
            } else {
                shared.add(one);
            }
        }
        while (shared.size() < sorted.size()) {
            for (var time : times) {
                var part = parts.get(time);
                if (!part.isEmpty()) {
                    shared.add(part.poll());
                }
            }
        }
        return shared;
    }

    static List<Cluster> cluster(List<Hit> hits, int max) {
        var sorted = new ArrayList<>(hits);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.id, b.id));
        var clusters = new ArrayList<Cluster>();
        Hit last = null;
        for (var hit : sorted) {
            if (last != null && (hit.id - last.id <= GAP_IDS || hit.date - last.date <= GAP_SECONDS)) {
                var cluster = clusters.remove(clusters.size() - 1);
                clusters.add(new Cluster(cluster.from, hit.id, cluster.score + hit.score));
            } else {
                clusters.add(new Cluster(hit.id, hit.id, hit.score));
            }
            last = hit;
        }
        Collections.sort(clusters, (a, b) -> a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(b.to, a.to));
        return new ArrayList<>(clusters.subList(0, Math.min(max, clusters.size())));
    }

    /**
     * The messages around the found ones: the closer, the more important.
     *
     * @param ranks of the found messages, gets the others
     * @param ids   in the order of the chat, in any direction
     * @param byId  the ids tell the distance, there can be other messages between them
     */
    static void spread(Map<Integer, Integer> ranks, List<Integer> ids, boolean byId) {
        for (int step : new int[]{1, -1}) {
            for (int i = step > 0 ? 1 : ids.size() - 2; i >= 0 && i < ids.size(); i += step) {
                int id = ids.get(i);
                int last = ids.get(i - step);
                if (ranks.containsKey(last)) {
                    ranks.merge(id, ranks.get(last) + FURTHER * (byId ? Math.abs(id - last) : 1), Math::min);
                }
            }
        }
    }

    /** For {@link #choose}: a message counts once for every search that finds it. */
    static void count(Map<Integer, Hit> hits, int id, int date, int score) {
        hits.merge(id, new Hit(id, date, score), (a, b) -> new Hit(id, date, a.score + b.score));
    }
}

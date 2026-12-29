package tw.nekomimi.nekogram.summary;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * What to look for in a chat to answer a question about it. A chat is too long to be read as a whole, and the search of
 * Telegram finds words and not a meaning: so a model names the words, the people and the days at first.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (SearchPlanTest).
 */
final class SearchPlan {

    static final int MAX_WORDS = 8;
    private static final int MAX_PEOPLE = 3;
    private static final int MAX_WORD_CHARS = 48;
    private static final int MAX_NAMES = 40;
    private static final int MAX_LINE_CHARS = 160;
    private static final int DAY = 24 * 60 * 60;
    // messages of one conversation
    private static final int GAP_IDS = 8;
    private static final int GAP_SECONDS = 10 * 60;
    // a message next to a found one matters as much as the third one after it
    private static final int FURTHER = 3;

    private static final Pattern FIELD = Pattern.compile("(?im)^[^\\p{L}\\n]*(WORDS|FROM|AFTER|BEFORE|LATEST)\\b[^\\p{L}\\p{N}\\n:=-]*[:=]");
    private static final Pattern TIME = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})(?:[ T]+(\\d{1,2}:\\d{2}))?");
    private static final Pattern LATEST = Pattern.compile("(?iu)\\b(new|news|latest|last|now)\\b|нов(ого|ин)|останн|зараз|последн|сейчас");

    /** One or two words each, the most telling ones first. */
    final List<String> words = new ArrayList<>();
    /** Whose messages are asked about. */
    final List<String> people = new ArrayList<>();
    /** The time that is asked about, 0 if it is not limited. */
    int after;
    int before;
    /** The question is about what is new. */
    boolean latest;

    static String system(String selfName, int maxWords) {
        return system(selfName, maxWords, false);
    }

    /** @param aboutMessage the question is about one message of the chat, {@link AiPrompts#aboutMessage} gives it */
    static String system(String selfName, int maxWords, boolean aboutMessage) {
        var prompt = new StringBuilder();
        prompt.append("The user asks a question about a Telegram chat. The chat is long, so its messages are found with a search by words. ");
        if (aboutMessage) {
            prompt.append("The question is about one message of the chat, it is given before the question; the user sees it, and the messages next to it are read anyway. ");
            prompt.append("Look for what the chat tells in other places about the things that the question asks. When the question only points at them, like \"what is it\" or \"who is that\", ");
            prompt.append("take their names from the message, from the part that the user has selected at first. Never search for the whole message. ");
        }
        prompt.append("You do not answer the question: you only say what to look for. Reply with these five lines and nothing else:\n");
        prompt.append("WORDS: up to ").append(maxWords).append(" searches separated by \";\", the most telling ones first. Each is one word, or two that stand together, as people would write them in this chat: ");
        prompt.append("the subject of the question, its synonyms and short forms, in every language of the chat, never the words that only ask. ");
        prompt.append("The search finds only the same form of a word, so give the forms that are used most, for example: проєкт; проєкту; project\n");
        prompt.append("FROM: the names of the people whose own messages are needed, separated by \";\", only if the question names them; otherwise -\n");
        appendTime(prompt);
        prompt.append("LATEST: yes if the question is about what is new, last or going on now; otherwise no\n");
        var name = SummaryPrompt.singleLine(selfName, 64).replace('"', '\'');
        if (!name.isEmpty()) {
            prompt.append("The user is called \"").append(name).append("\" in the chat.\n");
        }
        return prompt.append(SummaryPrompt.protect("The messages, the names and the title of the chat")).toString().trim();
    }

    private static void appendTime(StringBuilder prompt) {
        prompt.append("AFTER: the first day as YYYY-MM-DD, or YYYY-MM-DD HH:MM in the time zone of the user if the question tells hours or minutes, only if the question tells a time; otherwise -\n");
        prompt.append("BEFORE: the last day in the same form, only if the question tells when the time ends; otherwise -\n");
    }

    /** As {@link #system}, for the posts of all the channels of the user. */
    static String systemForPosts(int maxWords) {
        var prompt = new StringBuilder();
        prompt.append("The user looks for posts in the Telegram channels that they read, there are many of them. The posts are found with a search by words. ");
        prompt.append("You do not answer the question: you only say what to look for. Reply with these four lines and nothing else:\n");
        prompt.append("WORDS: up to ").append(maxWords).append(" searches separated by \";\", the most telling ones first. Each is two or three words that all have to be in a post, or one word if it is rare, such as a name. ");
        prompt.append("Write them as an author of such a post would, not as the question does: other names of the subject, synonyms, short and official forms, the place, the people. ");
        prompt.append("Most of them in the language of the question, one or two in another language that the news about it is written in. ");
        prompt.append("The search finds only the same form of a word, so give the forms that are used most, for example: новий міст; моста відкрили; міст Поділ; рух мостом\n");
        appendTime(prompt);
        prompt.append("LATEST: yes if the question is about what is new, last or going on now; otherwise no");
        return prompt.toString();
    }

    /** As {@link #user}. */
    static String userForPosts(long now, TimeZone timeZone, String earlier, String question, Collection<String> tried) {
        var prompt = new StringBuilder(AiPrompts.today(now, timeZone)).append(TimeZones.describeQuestion(question, now, timeZone)).append(earlier);
        appendTried(prompt, tried);
        return prompt.append(AiPrompts.questionTail(question).trim()).toString();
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
        prompt.append(getLine(chat, 128)).append(" (").append(type).append(").\n").append(AiPrompts.today(now, timeZone)).append(TimeZones.describeQuestion(question, now, timeZone));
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
        addAll(plan.words, get(answer, "WORDS"), tried, MAX_WORDS);
        addAll(plan.people, People.plain(get(answer, "FROM")), Collections.emptyList(), MAX_PEOPLE);
        plan.after = getTime(get(answer, "AFTER"), timeZone, false);
        plan.before = getTime(get(answer, "BEFORE"), timeZone, true);
        if (plan.after > 0 && plan.before > 0 && plan.after >= plan.before) {
            plan.after = plan.before = 0;
        }
        plan.latest = get(answer, "LATEST").toLowerCase(Locale.ROOT).startsWith("y");
        if (plan.isEmpty() && tried.isEmpty()) {
            plan.readQuestion(fallback);
        }
        return plan;
    }

    private boolean isEmpty() {
        return words.isEmpty() && people.isEmpty() && after == 0 && before == 0 && !latest;
    }

    /** A small model often gives only the words, without the names of the fields. */
    private void readUnnamed(String answer, String question, String fallback, Collection<String> names, Collection<String> tried) {
        var line = answer.split("\n", 2)[0];
        if (line.indexOf(';') >= 0 || !line.isEmpty() && line.length() <= MAX_WORD_CHARS && line.split("\\s+").length <= 2) {
            addAll(words, line, tried, MAX_WORDS);
        }
        latest = LATEST.matcher(question).find();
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
        return matcher.find() ? matcher.group(1).trim() : "";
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
     * Only inside of the time that the user has chosen.
     *
     * @param from 0 without a limit
     * @param to   the first second after it, 0 without a limit
     */
    void limit(int from, int to) {
        after = Math.max(after, from);
        before = before == 0 ? to : to == 0 ? before : Math.min(before, to);
        if (before > 0 && after >= before) {
            // the question is about another time, the choice is newer
            after = from;
            before = to;
        }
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
            return (int) time + (end ? exact ? 60 : DAY : 0);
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
        var sorted = new ArrayList<>(hits);
        Collections.sort(sorted, (a, b) -> a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(b.id, a.id));
        return new ArrayList<>(sorted.subList(0, Math.min(max, sorted.size())));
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

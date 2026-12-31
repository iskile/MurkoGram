package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Every message has a number in the prompt, "{12}", and a model ends a point with the numbers of its messages. The
 * popular ones, see {@link PopularPosts}, are marked as "{P12}" and get lines of their own. What the user sees instead,
 * the time, the figures and the links, comes from the messages and never from the model.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (MessageMarksTest).
 */
public class MessageMarks {

    /** The user gets a list of them; more would mean that the point is about everything. */
    private static final int MAX_SOURCES = 12;
    private static final int MAX_HEADING_CHARS = 128;

    // small models write the letter in the language of the chat and put several numbers into one mark
    // "{4-7}" of some models means all of these
    // every space can be matched in one way only: with two ways a long list without an end takes forever
    private static final String NUMBERS = "(?:[PpРрПп]\\s*)?\\d{1,5}(?:\\s*[,;\\-–]\\s*(?:[PpРрПп]\\s*)?\\d{1,5}){0,30}";
    // or change the brackets: a number in square ones is taken for a mark only with the letter. Double ones are a name
    private static final Pattern MARK = Pattern.compile("\\{\\s*(" + NUMBERS + ")\\s*\\}|(?<!\\[)\\[\\s*((?=[PpРрПп])" + NUMBERS + ")\\s*\\](?!\\])");
    // or give the time of a message
    private static final Pattern TIME = Pattern.compile("\\{\\s*\\d{1,2}:\\d{2}\\s*\\}");
    private static final Pattern NUMBER = Pattern.compile("(\\d+)(?:\\s*[\\-–]\\s*[PpРрПп]?\\s*(\\d+))?");
    /** The line that introduces a chat in the prompt; small models copy it. */
    private static final Pattern CHAT = Pattern.compile("^\\s*(?:={2,}\\s*(?:Chat:\\s*)?|Chat:\\s*)(.*?)\\s*=*\\s*$");
    private static final Pattern BULLET = Pattern.compile("^[•\\-*–—\\s]+");

    public static class Line {
        /** With the bullet, without the marks. */
        public final String text;
        /** The numbers of the messages it is about: the first ones that the model has named, oldest first. */
        public final List<Integer> sources;
        Line(String text, List<Integer> sources) {
            this.text = text;
            this.sources = sources;
        }
    }

    public static class Answer {
        /** About the popular messages. */
        public final List<Line> top = new ArrayList<>();
        public final List<Line> rest = new ArrayList<>();
    }

    static String mark(int number, boolean popular) {
        return popular ? "{P" + number + "} " : "{" + number + "} ";
    }

    /** A message cannot pretend to be another one. */
    static String withoutMarks(String text) {
        if (text.indexOf('{') < 0 && text.indexOf('[') < 0) {
            return text;
        }
        var matcher = MARK.matcher(text);
        var result = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(result, Matcher.quoteReplacement("(" + getNumbers(matcher) + ")"));
        }
        return matcher.appendTail(result).toString();
    }

    /** An answer without the marks, the ones of the names too. */
    public static String plain(String answer) {
        var result = new StringBuilder();
        for (var line : answer.split("\n", -1)) {
            result.append(result.length() == 0 ? "" : "\n").append(remove(line));
        }
        return People.plain(result.toString());
    }

    private static String getNumbers(Matcher matcher) {
        return matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
    }

    /** All the numbers of one mark. */
    private static List<Integer> read(String mark) {
        var numbers = new ArrayList<Integer>();
        var matches = NUMBER.matcher(mark);
        while (matches.find()) {
            int first = Integer.parseInt(matches.group(1));
            int last = matches.group(2) == null ? first : Integer.parseInt(matches.group(2));
            for (int number = first; number <= Math.max(first, last); number++) {
                // a range over half of the chat tells nothing, only its ends are taken
                if (number == first || number == last || last - first < MAX_SOURCES) {
                    numbers.add(number);
                }
            }
        }
        return numbers;
    }

    /** The messages that a text names. */
    static Set<Integer> find(String text) {
        var numbers = new HashSet<Integer>();
        var matcher = MARK.matcher(text);
        while (matcher.find()) {
            numbers.addAll(read(getNumbers(matcher)));
        }
        return numbers;
    }

    /** The same text without the numbers that are not among these. */
    static String keep(String text, Set<Integer> numbers) {
        var matcher = MARK.matcher(text);
        var result = new StringBuffer();
        while (matcher.find()) {
            var known = new StringBuilder();
            int count = 0;
            for (int number : read(getNumbers(matcher))) {
                // no more than a line has, a longer list is not a mark
                if (numbers.contains(number) && count++ < MAX_SOURCES) {
                    known.append(known.length() == 0 ? "" : ", ").append(number);
                }
            }
            // there is no such message, and the mark is removed as any other
            matcher.appendReplacement(result, "{" + (known.length() == 0 ? "0" : known) + "}");
        }
        return matcher.appendTail(result).toString();
    }

    private static String remove(String line) {
        line = TIME.matcher(line).replaceAll("{0}");
        var matcher = MARK.matcher(line);
        if (!matcher.find()) {
            return line;
        }
        // "{1}, {2}", "({1})" and ": " after a mark at the beginning
        return matcher.replaceAll("\u0000").replaceAll("\u0000(?:[\\s,;]*\u0000)+", "\u0000")
                .replaceAll("\\(\\s*\u0000\\s*\\)", "\u0000").replaceFirst("^([•\\-*–—\\s]*)\u0000\\s*:?\\s*", "$1")
                .replaceAll("\\s*\u0000\\s*(?=[.,;:!?)]|$)", "").replaceAll("\\s*\u0000\\s*", " ").replaceAll("\\s+$", "");
    }

    /**
     * An answer as lines with their messages. The points are in the order of time: a model begins with what seems
     * important to it, and the dates jump back and forth.
     *
     * @param numbers  the ones that were in the prompt, any other is only removed
     * @param popular  which of them are popular
     * @param headings the titles the lines get later: a model adds the same ones on its own
     */
    public static Answer parse(String text, Set<Integer> numbers, Set<Integer> popular, String... headings) {
        var answer = parseLines(text, numbers, popular, true, headings);
        Collections.sort(answer.top, (a, b) -> Integer.compare(a.sources.get(0), b.sources.get(0)));
        var sorted = sortPoints(answer.rest);
        answer.rest.clear();
        answer.rest.addAll(sorted);
        return answer;
    }

    /** The answer to a question: its lines stay in the order of the model, the first one is the answer itself. */
    public static List<Line> parseAnswer(String text, Set<Integer> numbers) {
        return parseLines(text, numbers, Collections.emptySet(), true).rest;
    }

    /**
     * A digest by topics: its points are about messages of several chats, so the numbers do not tell their order. The
     * messages of a point stay as the model has named them too, the one that tells the most is the first.
     */
    public static List<Line> parseTopics(String text, Set<Integer> numbers) {
        return parseLines(text, numbers, Collections.emptySet(), false).rest;
    }

    /** The name of a chat or of a topic, its points are below it. */
    static boolean isHeading(Line line) {
        return line.sources.isEmpty() && !BULLET.matcher(line.text).lookingAt() && isHeading(line.text.trim());
    }

    /**
     * @param text a line that names no messages. With a link it is not a name but something that a message wants to
     *             be seen, and it must not look like the words of the app.
     */
    static boolean isHeading(String text) {
        return !text.isEmpty() && text.length() <= MAX_HEADING_CHARS && !text.endsWith(".") && !text.contains(": ") && !AiLinks.isInvitation(text);
    }

    private static Answer parseLines(String text, Set<Integer> numbers, Set<Integer> popular, boolean sorted, String... headings) {
        var answer = new Answer();
        var used = new ArrayList<Integer>();
        for (var line : text.split("\n", -1)) {
            var matcher = MARK.matcher(line);
            var sources = new ArrayList<Integer>();
            boolean marked = false;
            while (matcher.find()) {
                marked = true;
                for (int number : read(getNumbers(matcher))) {
                    if (numbers.contains(number) && !sources.contains(number)) {
                        sources.add(number);
                    }
                }
            }
            line = CHAT.matcher(remove(line)).replaceFirst("$1");
            var words = BULLET.matcher(line).replaceFirst("").trim();
            if (marked && words.isEmpty()) {
                // a mark on a line of its own belongs to the point above
                addToLast(answer.rest, sources);
                continue;
            }
            if (!popular.isEmpty() && isHeading(words, headings)) {
                continue;
            }
            var fresh = new ArrayList<Integer>();
            for (int source : sources) {
                if (popular.contains(source) && !used.contains(source)) {
                    fresh.add(source);
                }
            }
            // a point about many messages is not about the popular one among them
            if (!fresh.isEmpty() && (fresh.contains(sources.get(0)) || fresh.size() * 2 >= sources.size())) {
                used.addAll(fresh);
                answer.top.add(new Line("• " + words, limit(sources)));
            } else if (!line.trim().isEmpty() || !answer.rest.isEmpty() && !answer.rest.get(answer.rest.size() - 1).text.isEmpty()) {
                // no empty lines at the beginning and no rows of them
                answer.rest.add(new Line(line.trim().isEmpty() ? "" : line, limit(sources)));
            }
        }
        while (!answer.rest.isEmpty() && answer.rest.get(answer.rest.size() - 1).text.isEmpty()) {
            answer.rest.remove(answer.rest.size() - 1);
        }
        if (sorted) {
            sortSources(answer.top);
            sortSources(answer.rest);
        }
        return answer;
    }

    private static void sortSources(List<Line> lines) {
        for (var line : lines) {
            Collections.sort(line.sources);
        }
    }

    /** By time, but only between two headings: every chat of a digest keeps its points. */
    private static List<Line> sortPoints(List<Line> lines) {
        var result = new ArrayList<Line>();
        // a point with the lines below it that have no messages of their own
        var points = new ArrayList<List<Line>>();
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            if (!line.sources.isEmpty()) {
                points.add(new ArrayList<>(Collections.singletonList(line)));
            } else if (points.isEmpty()) {
                result.add(line);
            } else if (line.text.isEmpty() && goesOn(lines, i + 1)) {
                // an empty line between two points
                continue;
            } else if (BULLET.matcher(line.text).lookingAt()) {
                points.get(points.size() - 1).add(line);
            } else {
                flush(points, result);
                result.add(line);
            }
        }
        flush(points, result);
        return result;
    }

    /** There are more points with messages before the next heading. */
    private static boolean goesOn(List<Line> lines, int from) {
        for (int i = from; i < lines.size(); i++) {
            var line = lines.get(i);
            if (!line.sources.isEmpty()) {
                return true;
            }
            if (!line.text.isEmpty() && !BULLET.matcher(line.text).lookingAt()) {
                return false;
            }
        }
        return false;
    }

    private static void flush(List<List<Line>> points, List<Line> result) {
        Collections.sort(points, (a, b) -> Integer.compare(a.get(0).sources.get(0), b.get(0).sources.get(0)));
        for (var point : points) {
            result.addAll(point);
        }
        points.clear();
    }

    private static List<Integer> limit(List<Integer> sources) {
        return new ArrayList<>(sources.subList(0, Math.min(MAX_SOURCES, sources.size())));
    }

    private static void addToLast(List<Line> lines, List<Integer> sources) {
        if (lines.isEmpty()) {
            return;
        }
        var last = lines.get(lines.size() - 1).sources;
        for (int source : sources) {
            if (last.size() < MAX_SOURCES && !last.contains(source)) {
                last.add(source);
            }
        }
    }

    private static boolean isHeading(String line, String[] headings) {
        var name = line.endsWith(":") ? line.substring(0, line.length() - 1).trim() : line;
        for (var heading : headings) {
            if (name.equalsIgnoreCase(heading)) {
                return true;
            }
        }
        return false;
    }
}

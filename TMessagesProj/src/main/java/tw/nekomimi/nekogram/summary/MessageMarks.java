package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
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

    /** More of them would only make the line longer. */
    private static final int MAX_SOURCES = 3;

    // small models write the letter in the language of the chat and put several numbers into one mark
    private static final String NUMBERS = "[PpРрПп]?\\s*\\d{1,5}(?:\\s*[,;]\\s*[PpРрПп]?\\s*\\d{1,5}){0,30}";
    // or change the brackets: a number in square ones is taken for a mark only with the letter
    private static final Pattern MARK = Pattern.compile("\\{\\s*(" + NUMBERS + ")\\s*\\}|\\[\\s*((?=[PpРрПп])" + NUMBERS + ")\\s*\\]");
    private static final Pattern NUMBER = Pattern.compile("\\d+");
    /** The line that introduces a chat in the prompt; small models copy it. */
    private static final Pattern CHAT = Pattern.compile("^\\s*(?:={2,}\\s*(?:Chat:\\s*)?|Chat:\\s*)(.*?)\\s*=*\\s*$");
    private static final Pattern BULLET = Pattern.compile("^[•\\-*–—\\s]+");

    public static class Line {
        /** With the bullet, without the marks. */
        public final String text;
        /** The numbers of the messages it is about, the first ones that the model has named. */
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

    /** An answer without the marks. */
    public static String plain(String answer) {
        var result = new StringBuilder();
        for (var line : answer.split("\n", -1)) {
            result.append(result.length() == 0 ? "" : "\n").append(remove(line));
        }
        return result.toString();
    }

    private static String getNumbers(Matcher matcher) {
        return matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
    }

    private static String remove(String line) {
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
     * An answer as lines with their messages.
     *
     * @param numbers  the ones that were in the prompt, any other is only removed
     * @param popular  which of them are popular
     * @param headings the titles the lines get later: a model adds the same ones on its own
     */
    public static Answer parse(String text, Set<Integer> numbers, Set<Integer> popular, String... headings) {
        var answer = new Answer();
        var used = new ArrayList<Integer>();
        for (var line : text.split("\n", -1)) {
            var matcher = MARK.matcher(line);
            var sources = new ArrayList<Integer>();
            boolean marked = false;
            while (matcher.find()) {
                marked = true;
                var matches = NUMBER.matcher(getNumbers(matcher));
                while (matches.find()) {
                    int number = Integer.parseInt(matches.group());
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
        return answer;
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

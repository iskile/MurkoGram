package tw.nekomimi.nekogram.summary;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A model can make up a phone number or mix up its digits, and the user would call a stranger. */
final class PhoneNumbers {

    private static final String SEPARATORS = " \t\u00a0\u202f()-\u2010\u2011\u2013\u2014./";
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern TIME = Pattern.compile("(?<!\\d)(?<!\\d[./])(?:"
            // 18.00, but not a part of 12.34.56
            + "(?:[01]?\\d|2[0-4])[.:][0-5]\\d|24/7"
            + "|(?:[0-2]?\\d|3[01])[./](?:0?\\d|1[0-2])[./](?:\\d{4}|\\d{2})|(?<!\\d-)(?:19|20)\\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])"
            + ")(?![./]?\\d)");
    // not seen, or only the picture of a key around a digit
    private static final Pattern HIDDEN = Pattern.compile("[\\p{Cf}\\ufe0f\\u20e3]");
    // what a number can begin with if it has no "+": not the hours "08-20"
    private static final Pattern NATIONAL = Pattern.compile("0|8|38|0[1-9]\\d+|80\\d{2,}|380\\d*");
    private static final Pattern CODE = Pattern.compile("3?8");
    // the code of the country can be left out in one of them
    private static final int COMPARED = 9;
    private static final int MAX_DIGITS = 13;
    // with a digit too many
    private static final int MAX_NATIONAL = 11;
    private static final int MAX_GAP = 3;
    private static final int MAX_SOURCE_GAP = 6;

    private PhoneNumbers() {
    }

    /**
     * @param sources where the numbers of the text can come from
     * @param instead of a number that is in none of them
     */
    static String hideUnknown(String text, Collection<String> sources, String instead) {
        Known known = null;
        StringBuilder result = null;
        int end = 0;
        for (var run : getRuns(withoutTimes(text), MAX_GAP, SEPARATORS)) {
            if (run.count(0, run.size()) < COMPARED || run.isCard()) {
                continue;
            }
            known = known == null ? new Known(sources) : known;
            // at first the real ones: other figures can stand before them
            var real = new boolean[run.size()];
            for (int first = 0; first < run.size(); first++) {
                int last = known.find(run, first);
                for (int i = first; i <= last; i++) {
                    real[i] = true;
                }
                first = Math.max(first, last);
            }
            for (int first = 0; first < run.size(); first++) {
                int limit = first;
                while (limit < run.size() && !real[limit]) {
                    limit++;
                }
                int last = run.findPhone(first, limit);
                if (last < 0 || known.has(run.getDigits(first, last))) {
                    continue;
                }
                int start = run.getStart(first);
                int stop = run.get(last)[1];
                if (text.charAt(start) == '(' && text.substring(start, stop).indexOf(')') < 0) {
                    // the bracket is around more than the number
                    start++;
                }
                result = result == null ? new StringBuilder() : result;
                result.append(text, end, start).append(instead);
                end = stop;
                first = last;
            }
        }
        return result == null ? text : result.append(text, end, text.length()).toString();
    }

    /** As long as the text: hours and dates are no part of a number. */
    private static String withoutTimes(String text) {
        var matcher = TIME.matcher(text);
        StringBuilder result = null;
        while (matcher.find()) {
            result = result == null ? new StringBuilder(text) : result;
            for (int i = matcher.start(); i < matcher.end(); i++) {
                result.setCharAt(i, ':');
            }
        }
        return result == null ? text : result.toString();
    }

    /** @param separators what can stand between the digits of a number, null: everything but letters */
    private static List<Run> getRuns(String text, int maxGap, String separators) {
        var runs = new ArrayList<Run>();
        Run run = null;
        int end = 0;
        var matcher = DIGITS.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            boolean isJoined = run != null && start - end <= maxGap;
            for (int i = end; i < start && isJoined; i++) {
                isJoined = separators == null ? !Character.isLetter(text.charAt(i)) : separators.indexOf(text.charAt(i)) >= 0;
            }
            if (!isJoined) {
                run = new Run(text);
                runs.add(run);
            }
            run.add(new int[]{start, matcher.end()});
            end = matcher.end();
        }
        return runs;
    }

    /** Groups of digits next to each other: a number, or several things. */
    private static final class Run extends ArrayList<int[]> {
        private final String text;

        Run(String text) {
            this.text = text;
        }

        int count(int from, int to) {
            int count = 0;
            for (int i = from; i < to; i++) {
                count += get(i)[1] - get(i)[0];
            }
            return count;
        }

        String getDigits(int first, int last) {
            var digits = new StringBuilder();
            for (int i = first; i <= last; i++) {
                digits.append(text, get(i)[0], get(i)[1]);
            }
            return digits.toString();
        }

        /** With the "+" and the bracket before it. */
        int getStart(int group) {
            int start = get(group)[0];
            for (int i = 0; i < 2 && start > 0 && "+(".indexOf(text.charAt(start - 1)) >= 0; i++) {
                start--;
            }
            return start;
        }

        boolean isInternational(int group) {
            return text.substring(getStart(group), get(group)[0]).indexOf('+') >= 0;
        }

        /** The next group surely goes on with the number: "45-67" and "(50) 123", not "67 (3 people)" and "67 – 3 people". */
        boolean isJoined(int group) {
            if (group + 1 >= size()) {
                return false;
            }
            var gap = text.substring(get(group)[1], get(group + 1)[0]);
            if (gap.endsWith("(")) {
                int end = get(group + 1)[1];
                return gap.length() <= 2 && end < text.length() && text.charAt(end) == ')';
            }
            return gap.length() == 1 && SEPARATORS.contains(gap) || gap.length() == 2 && gap.charAt(0) == ')';
        }

        /** The last group of what can only be a phone number, -1 if it is none, such as the code "AB0501234567". */
        int findPhone(int first, int limit) {
            boolean isInternational = first < limit && isInternational(first);
            if (first >= limit || !isInternational && (!NATIONAL.matcher(getDigits(first, first)).matches() || Character.isLetter(before(first)))) {
                return -1;
            }
            for (int last = first; last < limit && count(first, last + 1) <= MAX_DIGITS; last++) {
                if (isExact(getDigits(first, last), isInternational)) {
                    return isSum(first, last) ? -1 : last;
                }
            }
            // a foreign one, or with a digit too many or too few
            if (!isInternational && get(first)[1] - get(first)[0] < 3) {
                return -1;
            }
            int last = getJoinedEnd(first, limit, isInternational ? MAX_DIGITS : MAX_NATIONAL);
            return last < 0 || isSum(first, last) ? -1 : last;
        }

        private char before(int group) {
            return get(group)[0] == 0 ? ' ' : text.charAt(get(group)[0] - 1);
        }

        /** As far as the groups surely belong together, -1 if they are too short or too long for a number. */
        int getJoinedEnd(int first, int limit, int max) {
            int last = first;
            while (last + 1 < limit && isJoined(last) && count(first, last + 2) <= max) {
                last++;
            }
            int count = count(first, last + 1);
            return count < COMPARED || count > max ? -1 : last;
        }

        /** "80 000 000 000" */
        private boolean isSum(int first, int last) {
            if (last - first < 2 || !getDigits(last, last).equals("000")) {
                return false;
            }
            for (int i = first; i <= last; i++) {
                int length = get(i)[1] - get(i)[0];
                if (i == first ? length > 3 : length != 3) {
                    return false;
                }
            }
            return true;
        }

        /** Of a bank: "4149 4999 1234 5678", or the longer number of an account. */
        boolean isCard() {
            for (int i = 0; i < size() - 1; i++) {
                if (get(i)[1] - get(i)[0] != 4) {
                    return false;
                }
            }
            return size() >= 4 && get(size() - 1)[1] - get(size() - 1)[0] <= 5;
        }
    }

    /** As long as the numbers of Ukraine, or those that begin with +1 and +7. */
    private static boolean isExact(String number, boolean isInternational) {
        int length = number.length();
        if (isInternational) {
            return number.startsWith("380") ? length == 12 : length == 11 && (number.startsWith("1") || number.startsWith("7"));
        }
        return length == 10 && number.startsWith("0") && !number.startsWith("00") || length == 11 && number.startsWith("80") || length == 12 && number.startsWith("380");
    }

    /** The numbers are written there in many ways: with hidden signs, lines, or emoji for the digits. */
    private static final class Known {
        private final Set<String> numbers = new HashSet<>();
        // the ends of the numbers, and the digits that go on there, empty if none do
        private final Map<String, Set<String>> ends = new HashMap<>();

        Known(Collection<String> sources) {
            for (var source : sources) {
                var plain = HIDDEN.matcher(Normalizer.normalize(source, Normalizer.Form.NFKC)).replaceAll("");
                for (var run : getRuns(plain, MAX_SOURCE_GAP, null)) {
                    for (int first = 0; first < run.size(); first++) {
                        var number = new StringBuilder();
                        for (int last = first; last < run.size() && number.length() <= MAX_DIGITS; last++) {
                            number.append(run.text, run.get(last)[0], run.get(last)[1]);
                            if (number.length() >= COMPARED) {
                                numbers.add(number.toString());
                                ends.computeIfAbsent(getEnd(number.toString()), end -> new HashSet<>()).add(run.isJoined(last) ? run.getDigits(last + 1, last + 1) : "");
                            }
                        }
                    }
                }
            }
        }

        boolean has(String number) {
            return numbers.contains(number);
        }

        /** The last group of a number that is in the sources, -1 if none begins here. */
        int find(Run run, int first) {
            boolean isInternational = run.isInternational(first);
            if (!isInternational && first + 1 < run.size() && CODE.matcher(run.getDigits(first, first)).matches() && run.getDigits(first + 1, first + 1).startsWith("0")) {
                // the number begins after the code, which can be the end of another one: "067 123 45 38 / 050 123 45 67"
                return -1;
            }
            for (int last = first; last < run.size() && run.count(first, last + 1) <= MAX_DIGITS; last++) {
                var number = run.getDigits(first, last);
                if (isExact(number, isInternational) && ends.containsKey(getEnd(number))) {
                    return last;
                }
            }
            if (isInternational && !run.getDigits(first, run.size() - 1).startsWith("380")) {
                for (int last = run.getJoinedEnd(first, run.size(), MAX_DIGITS); last >= first && run.count(first, last + 1) >= COMPARED; last--) {
                    // the beginning of a known number is not enough
                    var next = ends.get(getEnd(run.getDigits(first, last)));
                    if (next != null && (next.contains("") || !run.isJoined(last))) {
                        return last;
                    }
                }
            }
            return -1;
        }

        private static String getEnd(String number) {
            return number.substring(number.length() - COMPARED);
        }
    }
}

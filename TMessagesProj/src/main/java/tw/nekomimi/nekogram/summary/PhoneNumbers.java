package tw.nekomimi.nekogram.summary;

import java.util.Collection;
import java.util.regex.Pattern;

/** A model can make up a phone number or mix up its digits, and the user would call a stranger. */
final class PhoneNumbers {

    private static final String BETWEEN = "[\\s\\u00a0\\u202f()\\-\u2010\u2011\u2013.]";
    private static final Pattern NUMBER = Pattern.compile("(?<![\\p{L}\\d])[+(]{0,2}\\d(?:" + BETWEEN + "{0,3}\\d){6,14}(?!\\d)");
    private static final Pattern DATE = Pattern.compile("\\b(?:\\d{1,2}\\.\\d{1,2}\\.\\d{2,4}|\\d{4}-\\d{2}-\\d{2})\\b");
    private static final Pattern SEPARATOR = Pattern.compile(BETWEEN);
    private static final Pattern NO_DIGIT = Pattern.compile("\\D");
    // the code of the country can be left out in one of them
    private static final int COMPARED = 9;

    private PhoneNumbers() {
    }

    /**
     * @param sources where the numbers of the text can come from
     * @param instead of a number that is in none of them
     */
    static String hideUnknown(String text, Collection<String> sources, String instead) {
        var matcher = NUMBER.matcher(text);
        StringBuilder result = null;
        StringBuilder known = null;
        int end = 0;
        while (matcher.find()) {
            String number = matcher.group();
            String digits = NO_DIGIT.matcher(number).replaceAll("");
            if (!isPhone(number, digits)) {
                continue;
            }
            if (known == null) {
                known = new StringBuilder();
                for (var source : sources) {
                    known.append(SEPARATOR.matcher(source).replaceAll("")).append('\n');
                }
            }
            if (known.indexOf(digits.substring(Math.max(0, digits.length() - COMPARED))) >= 0) {
                continue;
            }
            result = result == null ? new StringBuilder() : result;
            result.append(text, end, matcher.start()).append(instead);
            end = matcher.end();
        }
        return result == null ? text : result.append(text, end, text.length()).toString();
    }

    /** "1 500 000", "18.00-20.00" and a date are none. */
    private static boolean isPhone(String number, String digits) {
        if (DATE.matcher(number).find()) {
            return false;
        }
        return number.startsWith("+") || number.startsWith("(0") || digits.length() == 10 && digits.startsWith("0") && !digits.startsWith("00")
                || digits.length() == 11 && digits.startsWith("80") || digits.length() == 12 && digits.startsWith("380");
    }
}

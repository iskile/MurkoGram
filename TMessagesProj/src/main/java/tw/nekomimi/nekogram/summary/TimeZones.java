package tw.nekomimi.nekogram.summary;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a model is told about the time zone of the user. The difference to a zone that a text names is counted here,
 * because models make mistakes in it. Without Android, so that it can be tested.
 */
final class TimeZones {

    private static final int MAX_NAMED = 4;
    // the search takes time, and it is done while the window waits
    private static final int MAX_CHARS = 100000;
    // messages are about what comes soon
    private static final int AHEAD_DAYS = 30;
    private static final long DAY = 24 * 60 * 60;

    // the letters mean one offset, or the time of a place with its summer time
    private static final Map<String, String> ZONES = new LinkedHashMap<>();
    // "15:00 est", "9 am pst": the others are also words in small letters
    private static final Set<String> SMALL = Set.of("utc", "gmt", "pst", "pdt", "est", "edt", "cst", "cet", "cest", "eet", "eest", "msk", "мск", "Мск", "Msk");
    // the names of places, in the order of their groups
    private static final List<String> PLACES = List.of("Europe/Kyiv", "GMT+03:00", "GMT", "Europe/London", "America/New_York", "America/Los_Angeles", "America/Chicago", "America/Denver");

    static {
        for (var zone : new String[][]{
                {"UTC", "GMT"}, {"GMT", "GMT"},
                {"PST", "GMT-08:00"}, {"PDT", "GMT-07:00"}, {"PT", "America/Los_Angeles"},
                {"MST", "GMT-07:00"}, {"MDT", "GMT-06:00"}, {"MT", "America/Denver"},
                {"CST", "GMT-06:00"}, {"CDT", "GMT-05:00"}, {"CT", "America/Chicago"},
                {"EST", "GMT-05:00"}, {"EDT", "GMT-04:00"}, {"ET", "America/New_York"},
                {"BST", "GMT+01:00"}, {"WET", "GMT"}, {"WEST", "GMT+01:00"},
                {"CET", "GMT+01:00"}, {"CEST", "GMT+02:00"}, {"EET", "GMT+02:00"}, {"EEST", "GMT+03:00"},
                {"MSK", "GMT+03:00"}, {"МСК", "GMT+03:00"},
                {"JST", "GMT+09:00"}, {"KST", "GMT+09:00"}, {"SGT", "GMT+08:00"}, {"HKT", "GMT+08:00"},
                {"AEST", "GMT+10:00"}, {"AEDT", "GMT+11:00"},
        }) {
            ZONES.put(zone[0], zone[1]);
        }
    }

    // without the end of a line
    private static final String SPACE = "[ \\t\u00A0\u202F]";
    // only right after a time: the same letters mean a lot of other things. A sign with a space after it is a range: "10:00 UTC - 12:00 UTC"
    private static final Pattern NAMED = Pattern.compile("(?<!\\d)\\d{1,2}([:.]\\d{2})?(?!\\d)" + SPACE + "*([ap]\\.?m\\.?(?![\\p{L}\\d]))?" + SPACE + "*(?:"
            + "(?:\\(" + SPACE + "*)?(?:(?:за|по)" + SPACE + "+)?\\(?(?:"
            + "(UTC|GMT)(?:" + SPACE + "*+((?:\\+" + SPACE + "?|[−–-])\\d{1,2}+(?::?\\d{2})?+)(?![\\d:])(?!" + SPACE + "*(?:" + String.join("|", sorted()) + "|[ap]\\.?m)(?!\\p{L})))?(?![\\p{L}\\d])"
            + "|(" + String.join("|", sorted()) + ")(?![\\p{L}\\d]))"
            + "|("
            + place("київ(?:ськ\\p{L}+)?|києв\\p{L}*|киев\\p{L}*", "kyiv|kiev")
            + "|" + place("москов\\p{L}+|москв\\p{L}+", "moscow")
            + "|" + place("гр[іи]нв[іи]ч\\p{L}*", "greenwich")
            + "|" + place("лондон\\p{L}*", "london")
            + "|" + american("eastern") + "|" + american("pacific") + "|" + american("central") + "|" + american("mountain")
            + "))", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // its groups; Android has no names for them before 8.0
    private static final int MINUTES = 1;
    private static final int HALF = 2;
    private static final int ZERO = 3;
    private static final int OFFSET = 4;
    private static final int LETTERS = 5;
    private static final int PLACE = 6;
    private static final int FIRST_PLACE = 7;

    /** @param date when it was written, seconds: the difference between two zones is not the same all the year */
    record Text(String text, long date) {

        static List<String> plain(List<Text> texts) {
            var plain = new ArrayList<String>();
            for (var text : texts) {
                plain.add(text.text);
            }
            return plain;
        }
    }

    private record Difference(TimeZone zone, int minutes, long first, long last) {
    }

    private TimeZones() {
    }

    private static ArrayList<String> sorted() {
        var names = new ArrayList<>(ZONES.keySet());
        names.sort((a, b) -> b.length() - a.length());
        return names;
    }

    /** "за Києвом", "(Київ)", "за київським часом", "Kyiv time". A bare name after a time is more often what happens there. */
    private static String place(String slavic, String english) {
        return "((?:за|по)\\s+(?:" + slavic + ")(?:\\s+(?:часом|часу|времени))?(?!\\p{L})|\\((?:за\\s+|по\\s+)?(?:" + slavic + "|" + english + ")(?:\\s+(?:час\\p{L}*|врем\\p{L}+|time))?\\s*\\)|(?:" + english + ")\\s+time(?!\\p{L}))";
    }

    private static String american(String name) {
        return "(\\(?" + name + "(?:\\s+(?:standard\\s+|daylight\\s+)?time(?!\\p{L})|(?=\\s*(?:[.,;:)!?/\\n]|$))))";
    }

    /**
     * @param texts what the user asks about, to name the zones that are in it
     * @param now   seconds
     * @param small for a model with little room: nothing if there is nothing to convert
     * @param shared other people read the answer, and they can live by other clocks
     */
    static String describe(Iterable<Text> texts, long now, TimeZone own, boolean small, boolean shared) {
        var differences = getDifferences(texts, own);
        boolean isOther = false;
        for (var zone : differences.values()) {
            for (var difference : zone) {
                isOther |= difference.minutes != 0 || !tellChange(difference, own).isEmpty();
            }
        }
        if (small && !isOther) {
            return "";
        }
        var text = new StringBuilder(describeOwn(now, own)).append("The times when the messages were written are in it. A time in a text that does not name its zone stays as it is.\n");
        if (!differences.isEmpty()) {
            text.append("Zones in the text: ").append(tell(differences, own)).append(".\n");
        }
        if (isOther) {
            text.append("After a time in a zone that is not the user's write in brackets what it is ").append(shared ? "in the time of " + own.getID() + " and name this place there, never as the time of the reader" : "for the user")
                    .append(", with the date if the day is another one.\n");
        }
        return text.toString();
    }

    /** For a search: the model answers with the time of the user. */
    static String describeQuestion(String question, long now, TimeZone own) {
        var differences = getDifferences(List.of(new Text(question, now)), own);
        return describeOwn(now, own) + (differences.isEmpty() ? "" : "Zones in the question: " + tell(differences, own) + ".") + "\n";
    }

    private static String describeOwn(long now, TimeZone own) {
        return "The time zone of the user is " + own.getID() + ", " + name(own.getOffset(now * 1000)) + ". ";
    }

    /** By the name of the zone. */
    private static Map<String, List<Difference>> getDifferences(Iterable<Text> texts, TimeZone own) {
        var found = new LinkedHashMap<String, TreeMap<Integer, Difference>>();
        int left = MAX_CHARS;
        for (var one : texts) {
            if (one.text == null || left <= 0) {
                continue;
            }
            var matcher = NAMED.matcher(one.text.length() > left ? one.text.substring(0, left) : one.text);
            left -= one.text.length();
            while (matcher.find()) {
                String named = getName(matcher);
                var zone = named == null ? null : getZone(matcher, named);
                if (zone == null || !found.containsKey(named) && found.size() >= MAX_NAMED) {
                    continue;
                }
                int minutes = getMinutes(zone, own, one.date);
                found.computeIfAbsent(named, key -> new TreeMap<>()).merge(minutes, new Difference(zone, minutes, one.date, one.date),
                        (a, b) -> new Difference(zone, minutes, Math.min(a.first, b.first), Math.max(a.last, b.last)));
            }
        }
        var differences = new LinkedHashMap<String, List<Difference>>();
        found.forEach((named, all) -> differences.put(named, new ArrayList<>(all.values())));
        return differences;
    }

    private static int getMinutes(TimeZone zone, TimeZone own, long date) {
        return (own.getOffset(date * 1000) - zone.getOffset(date * 1000)) / 60000;
    }

    /** What the text calls the zone, null if it is something else. */
    private static String getName(Matcher matcher) {
        // "10 ET" and "5 CT" are more often not a time
        boolean isTime = matcher.group(HALF) != null || matcher.group(MINUTES) != null && matcher.group(MINUTES).startsWith(":");
        if (matcher.group(PLACE) != null) {
            for (int i = FIRST_PLACE + 4; i < FIRST_PLACE + PLACES.size(); i++) {
                if (matcher.group(i) != null && !isTime) {
                    return null;
                }
            }
            return matcher.group(PLACE).replaceAll("[()]", "").trim().replaceAll("\\s+", " ");
        }
        String letters = matcher.group(ZERO) != null ? matcher.group(ZERO) : matcher.group(LETTERS);
        if (!letters.equals(letters.toUpperCase(Locale.ROOT)) && !(isTime && SMALL.contains(letters))) {
            return letters.equalsIgnoreCase("мск") ? letters : null;
        }
        if (letters.length() == 2 && !isTime) {
            return null;
        }
        String offset = matcher.group(OFFSET);
        return offset == null || parse(offset) == null ? letters : letters + offset.replaceAll("[−–]", "-").replaceAll(SPACE, "");
    }

    private static TimeZone getZone(Matcher matcher, String named) {
        if (matcher.group(PLACE) != null) {
            for (int i = 0; i < PLACES.size(); i++) {
                if (matcher.group(FIRST_PLACE + i) != null) {
                    return TimeZone.getTimeZone(PLACES.get(i));
                }
            }
            return null;
        }
        var letters = ZONES.get(named.toUpperCase(Locale.ROOT));
        return letters != null ? TimeZone.getTimeZone(letters) : parse(matcher.group(OFFSET));
    }

    private static TimeZone parse(String offset) {
        var digits = offset.replaceAll("\\D", "");
        int hours = Integer.parseInt(digits.length() > 2 ? digits.substring(0, digits.length() - 2) : digits);
        int minutes = digits.length() > 2 ? Integer.parseInt(digits.substring(digits.length() - 2)) : 0;
        boolean isEast = offset.startsWith("+");
        // nobody lives further
        if (hours > (isEast ? 14 : 11) || minutes > 59) {
            return null;
        }
        return TimeZone.getTimeZone(String.format(Locale.US, "GMT%s%02d:%02d", isEast ? "+" : "-", hours, minutes));
    }

    private static String tell(Map<String, List<Difference>> differences, TimeZone own) {
        var zones = new ArrayList<String>();
        differences.forEach((named, all) -> {
            if (all.size() == 1) {
                var only = all.get(0);
                String change = tellChange(only, own);
                zones.add(only.minutes == 0 && change.isEmpty() ? named + " is the same time as the user's" : "from " + named + " to the time of the user " + tell(only.minutes) + change);
                return;
            }
            var parts = new ArrayList<String>();
            for (var difference : all) {
                String first = day(difference.first, own);
                String last = day(difference.last, own);
                parts.add(tell(difference.minutes) + (first.equals(last) ? " in the messages of " + first : " in the messages from " + first + " to " + last));
            }
            zones.add("from " + named + " to the time of the user " + String.join(", ", parts));
        });
        return String.join("; ", zones);
    }

    /** The clocks change soon after the message, and it can be about a day after that. */
    private static String tellChange(Difference difference, TimeZone own) {
        for (int i = 1; i <= AHEAD_DAYS; i++) {
            long date = difference.last + i * DAY;
            int minutes = getMinutes(difference.zone, own, date);
            if (minutes != difference.minutes) {
                return ", but " + tell(minutes) + " for a time after " + day(date - DAY, own);
            }
        }
        return "";
    }

    private static String tell(int difference) {
        int minutes = Math.abs(difference);
        if (minutes == 0) {
            return "add nothing";
        }
        String text = (difference > 0 ? "add " : "subtract ") + minutes / 60 + (minutes / 60 == 1 ? " hour" : " hours");
        return minutes % 60 == 0 ? text : text + " " + minutes % 60 + " minutes";
    }

    private static String day(long date, TimeZone own) {
        var format = new SimpleDateFormat("d MMMM yyyy", Locale.US);
        format.setTimeZone(own);
        return format.format(new Date(date * 1000));
    }

    private static String name(int offset) {
        int minutes = Math.abs(offset) / 60000;
        return String.format(Locale.US, "UTC%s%02d:%02d", offset < 0 ? "-" : "+", minutes / 60, minutes % 60);
    }
}

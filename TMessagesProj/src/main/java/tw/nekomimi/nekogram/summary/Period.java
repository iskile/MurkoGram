package tw.nekomimi.nekogram.summary;

/**
 * The time that a summary, a digest or a search is about, whether the messages are read or not.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (PeriodTest).
 *
 * @param last so many seconds before the moment when it is used, 0 for a fixed time
 * @param from the first second of a fixed time
 * @param to   the first second after it, 0 if it goes on until now
 */
public record Period(int last, int from, int to) {

    public static final int MINUTE = 60;
    public static final int HOUR = 60 * MINUTE;
    public static final int DAY = 24 * HOUR;
    public static final int WEEK = 7 * DAY;

    private static final int[] UNITS = {WEEK, DAY, HOUR, MINUTE};
    private static final int MAX_LAST = 520 * WEEK;

    public static Period ofLast(int seconds) {
        return new Period(Math.max(MINUTE, Math.min(MAX_LAST, seconds)), 0, 0);
    }

    /** @param to 0 until now */
    public static Period between(int from, int to) {
        if (to > 0 && to < from) {
            return new Period(0, Math.max(1, to), from);
        }
        return new Period(0, Math.max(1, from), Math.max(0, to));
    }

    /** The first second, at least 1. */
    public int getStart(long now) {
        return last > 0 ? (int) Math.max(1, now - last) : from;
    }

    /** What is written from now on belongs to it too. */
    public boolean goesOn() {
        return to == 0;
    }

    /** The longest unit that measures {@link #last} without a rest. "The last day" or "week" could be the one of the calendar, so these are told in hours and days. */
    public int getUnit() {
        for (int unit : UNITS) {
            if (last % unit == 0 && (last > unit || unit < DAY)) {
                return unit;
            }
        }
        return MINUTE;
    }

    public int getAmount() {
        return last / getUnit();
    }

    /** For the settings and the saved summaries. */
    public String write() {
        return last > 0 ? String.valueOf(last) : from + "-" + to;
    }

    /** Null if there is none. */
    public static Period read(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            int dash = text.indexOf('-');
            int first = Integer.parseInt(dash < 0 ? text : text.substring(0, dash));
            if (first <= 0) {
                return null;
            }
            return dash < 0 ? ofLast(first) : between(first, Integer.parseInt(text.substring(dash + 1)));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

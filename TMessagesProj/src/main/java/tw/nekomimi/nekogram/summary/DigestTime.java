package tw.nekomimi.nekogram.summary;

import java.util.Calendar;
import java.util.TimeZone;

/** When the daily digest is made. Plain Java, unit-tested on the JVM. */
final class DigestTime {

    /** The phone was off or the app was stopped at the hour: the digest is still made that soon after it. */
    static final long LATE_MS = 6 * 60 * 60 * 1000L;

    private DigestTime() {
    }

    /**
     * @param minutes since midnight
     * @param last    when the last one was made or the digest was turned on
     * @return the time of the next one, now if one has been missed
     */
    static long next(long now, int minutes, long last, TimeZone zone) {
        var calendar = getToday(now, minutes, zone);
        if (calendar.getTimeInMillis() <= now) {
            calendar.add(Calendar.DAY_OF_YEAR, 1);
        }
        long next = calendar.getTimeInMillis();
        calendar.add(Calendar.DAY_OF_YEAR, -1);
        long previous = calendar.getTimeInMillis();
        return last < previous && now - previous < LATE_MS ? now : next;
    }

    /** How long ago the hour was. A digest of the last day goes back from there: a late one must not lose what came before the last one was made. */
    static long getDelay(long now, int minutes, TimeZone zone) {
        var calendar = getToday(now, minutes, zone);
        if (calendar.getTimeInMillis() > now) {
            calendar.add(Calendar.DAY_OF_YEAR, -1);
        }
        return now - calendar.getTimeInMillis();
    }

    private static Calendar getToday(long now, int minutes, TimeZone zone) {
        var calendar = Calendar.getInstance(zone);
        calendar.setTimeInMillis(now);
        calendar.set(Calendar.HOUR_OF_DAY, minutes / 60);
        calendar.set(Calendar.MINUTE, minutes % 60);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar;
    }

    /** Whether it is the time to make it, for an alarm that can come late or twice. */
    static boolean isDue(long now, int minutes, long last, TimeZone zone) {
        return next(now, minutes, last, zone) == now;
    }
}

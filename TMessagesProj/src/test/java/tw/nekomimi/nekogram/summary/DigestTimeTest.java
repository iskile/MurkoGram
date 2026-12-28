package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Calendar;
import java.util.TimeZone;

public class DigestTimeTest {

    private static final TimeZone KYIV = TimeZone.getTimeZone("Europe/Kyiv");
    private static final int EIGHT = 8 * 60;

    private static long time(int month, int day, int hour, int minute) {
        var calendar = Calendar.getInstance(KYIV);
        calendar.clear();
        calendar.set(2026, month - 1, day, hour, minute);
        return calendar.getTimeInMillis();
    }

    @Test
    public void todayOrTomorrow() {
        long yesterday = time(5, 9, 8, 0);
        assertEquals(time(5, 10, 8, 0), DigestTime.next(time(5, 10, 7, 0), EIGHT, yesterday, KYIV));
        // it has just been made
        assertEquals(time(5, 11, 8, 0), DigestTime.next(time(5, 10, 8, 2), EIGHT, time(5, 10, 8, 2), KYIV));
        assertEquals(time(6, 1, 8, 0), DigestTime.next(time(5, 31, 9, 0), EIGHT, time(5, 31, 8, 0), KYIV));
        assertEquals(time(5, 11, 0, 0), DigestTime.next(time(5, 10, 0, 1), 0, time(5, 10, 0, 0), KYIV));
    }

    @Test
    public void missedOneIsMadeSoonAfterItsHour() {
        long yesterday = time(5, 9, 8, 3);
        assertEquals(time(5, 10, 10, 0), DigestTime.next(time(5, 10, 10, 0), EIGHT, yesterday, KYIV));
        assertEquals(time(5, 11, 8, 0), DigestTime.next(time(5, 10, 14, 1), EIGHT, yesterday, KYIV));
        // turned on after the hour: nothing is missed
        assertEquals(time(5, 11, 8, 0), DigestTime.next(time(5, 10, 10, 0), EIGHT, time(5, 10, 9, 59), KYIV));
        // before midnight
        assertEquals(time(5, 11, 1, 0), DigestTime.next(time(5, 11, 1, 0), 23 * 60, time(5, 9, 23, 0), KYIV));
    }

    @Test
    public void lateOneGoesBackFromItsHour() {
        assertEquals(0, DigestTime.getDelay(time(5, 10, 8, 0), EIGHT, KYIV));
        assertEquals(5 * 60 * 60 * 1000L, DigestTime.getDelay(time(5, 10, 13, 0), EIGHT, KYIV));
        // over midnight, and over the change of the clocks
        assertEquals(2 * 60 * 60 * 1000L, DigestTime.getDelay(time(5, 11, 1, 0), 23 * 60, KYIV));
        assertEquals(5 * 60 * 60 * 1000L, DigestTime.getDelay(time(3, 29, 5, 0), 23 * 60, KYIV));
    }

    @Test
    public void theHourStaysWhenTheClocksChange() {
        assertEquals(time(3, 29, 8, 0), DigestTime.next(time(3, 28, 9, 0), EIGHT, time(3, 28, 8, 0), KYIV));
        assertEquals(23 * 60 * 60 * 1000L, time(3, 29, 8, 0) - time(3, 28, 8, 0));
        assertEquals(time(10, 25, 8, 0), DigestTime.next(time(10, 24, 9, 0), EIGHT, time(10, 24, 8, 0), KYIV));
    }

    @Test
    public void alarmThatComesTwiceStartsItOnce() {
        long alarm = time(5, 10, 8, 40);
        // also when it was turned on half a minute before its hour
        assertTrue(DigestTime.isDue(alarm, EIGHT, time(5, 10, 7, 59) + 30000, KYIV));
        assertFalse(DigestTime.isDue(alarm + 1000, EIGHT, alarm, KYIV));
        assertFalse(DigestTime.isDue(time(5, 10, 7, 59), EIGHT, time(5, 9, 8, 0), KYIV));
        assertFalse(DigestTime.isDue(time(5, 10, 14, 0), EIGHT, time(5, 9, 8, 0), KYIV));
    }
}

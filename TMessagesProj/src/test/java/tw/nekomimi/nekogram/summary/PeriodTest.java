package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.TimeZone;

public class PeriodTest {

    private static final int NOW = 1_798_416_000; // 2026-12-28

    @Test
    public void lastHoursMoveWithTheClock() {
        var period = Period.ofLast(3 * Period.HOUR);
        assertEquals(NOW - 10800, period.getStart(NOW));
        assertEquals(NOW - 10800 + 60, period.getStart(NOW + 60));
        assertTrue(period.goesOn());
        assertEquals(1, period.getStart(100));
        assertEquals(Period.MINUTE, Period.ofLast(-5).last());
        assertTrue(Period.ofLast(Integer.MAX_VALUE).last() > 0);
    }

    @Test
    public void fixedTime() {
        var period = Period.between(NOW, NOW + 60);
        assertEquals(NOW, period.getStart(NOW + 1000));
        assertFalse(period.goesOn());
        assertTrue(Period.between(NOW, 0).goesOn());
        // the other way round
        assertEquals(period, Period.between(NOW + 60, NOW));
    }

    @Test
    public void units() {
        for (int[] expected : new int[][]{{30 * 60, Period.MINUTE, 30}, {3600, Period.HOUR, 1}, {86400, Period.HOUR, 24}, {36 * 3600, Period.HOUR, 36}, {48 * 3600, Period.DAY, 2}, {3 * 86400, Period.DAY, 3}, {7 * 86400, Period.DAY, 7}, {14 * 86400, Period.WEEK, 2}, {90 * 60, Period.MINUTE, 90}}) {
            var period = Period.ofLast(expected[0]);
            assertEquals(expected[1], period.getUnit());
            assertEquals(expected[2], period.getAmount());
        }
    }

    @Test
    public void isKept() {
        for (var period : new Period[]{Period.ofLast(Period.DAY), Period.between(NOW, 0), Period.between(NOW, NOW + 60)}) {
            assertEquals(period, Period.read(period.write()));
        }
        for (var text : new String[]{null, "", "x", "0", "-5", "5-x", "99999999999"}) {
            assertNull(text, Period.read(text));
        }
    }

    @Test
    public void questionTellsItsTime() {
        var utc = TimeZone.getTimeZone("UTC");
        assertTrue(AiPrompts.limited(new SearchPlan.Time(List.of(new SearchPlan.Range(NOW, 0)), false), false, false, utc).contains("from Monday, 2026-12-28 00:00 to now"));
        assertTrue(AiPrompts.limited(new SearchPlan.Time(List.of(new SearchPlan.Range(NOW, NOW + 3600)), false), false, false, utc).contains("to Monday, 2026-12-28 01:00"));
    }
}

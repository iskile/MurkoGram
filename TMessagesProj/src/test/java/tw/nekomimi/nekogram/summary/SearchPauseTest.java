package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class SearchPauseTest {

    @Test
    public void readsTheSeconds() {
        assertEquals(37, SearchPause.parse("FLOOD_WAIT_37"));
        assertEquals(1200, SearchPause.parse("FLOOD_PREMIUM_WAIT_1200"));
        assertEquals(60, SearchPause.parse("FLOOD_WAIT"));
        assertEquals(60, SearchPause.parse(null));
        assertEquals(60, SearchPause.parse("FLOOD_WAIT_99999999999999"));
    }

    @Test
    public void lastsAsLongAsTelegramSays() {
        SearchPause.remember(1, "FLOOD_WAIT_300", 1000);
        assertEquals(5, SearchPause.getMinutes(1, 1000));
        assertEquals(1, SearchPause.getMinutes(1, 1250));
        // over before a plan is ready
        assertEquals(0, SearchPause.getMinutes(1, 1291));
        assertEquals(0, SearchPause.getMinutes(2, 1000));
        // a shorter one does not end it
        SearchPause.remember(1, "FLOOD_WAIT_5", 1010);
        assertEquals(5, SearchPause.getMinutes(1, 1010));
        SearchPause.forget(1);
        assertEquals(0, SearchPause.getMinutes(1, 1000));
    }
}

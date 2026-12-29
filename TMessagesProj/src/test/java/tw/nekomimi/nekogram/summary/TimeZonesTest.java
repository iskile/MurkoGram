package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.TimeZone;

public class TimeZonesTest {

    private static final long WINTER = 1798497000L; // 28 December 2026, 22:30 UTC
    private static final long SUMMER = 1782900000L; // 1 July 2026
    private static final TimeZone KYIV = TimeZone.getTimeZone("Europe/Kyiv");

    private static String describe(String text, long date) {
        return TimeZones.describe(List.of(new TimeZones.Text(text, date)), date, KYIV, false, false);
    }

    private static String describeSmall(String text) {
        return TimeZones.describe(List.of(new TimeZones.Text(text, WINTER)), WINTER, KYIV, true, false);
    }

    @Test
    public void zoneOfTheUserIsNamed() {
        assertTrue(describe("", WINTER).startsWith("The time zone of the user is Europe/Kyiv, UTC+02:00. "));
        assertTrue(describe("", SUMMER).contains("UTC+03:00"));
        assertTrue(TimeZones.describe(List.of(), WINTER, TimeZone.getTimeZone("America/St_Johns"), false, false).contains("UTC-03:30"));
        assertFalse(describe("о 16:00", WINTER).contains("Zones in the text"));
    }

    @Test
    public void differenceIsCounted() {
        assertTrue(describe("Starts at 4pm PST", WINTER).contains("from PST to the time of the user add 10 hours"));
        assertTrue(describe("Starts at 4 p.m. PT", SUMMER).contains("from PT to the time of the user add 10 hours"));
        assertTrue(describe("16:00 (UTC)", WINTER).contains("from UTC to the time of the user add 2 hours"));
        assertTrue(describe("16:00 UTC+3", WINTER).contains("from UTC+3 to the time of the user subtract 1 hour"));
        assertTrue(describe("16:00 GMT −05:30", WINTER).contains("from GMT-05:30 to the time of the user add 7 hours 30 minutes"));
        assertTrue(describe("о 12:00 за мск", SUMMER).contains("мск is the same time as the user's"));
        assertTrue(describe("9:00 EET", WINTER).contains("EET is the same time"));
    }

    @Test
    public void lettersWithoutATimeAreNotAZone() {
        assertFalse(describe("PST files and the ET movie, версія UTC", WINTER).contains("Zones"));
        assertFalse(describe("5 CTO of 10 ETH", WINTER).contains("Zones"));
        assertFalse(describe("5 MT of steel, 2 CT scans, 20 PT, 3.5 CT, 15:00 west gate", WINTER).contains("Zones"));
        assertFalse(describe("о 15:00 Києвом пройде марш, 15:00 у Києві, 8:00 eastern Europe wakes up", WINTER).contains("Zones"));
    }

    @Test
    public void rangeIsNotAnOffset() {
        for (var range : new String[]{"10:00 UTC - 12:00 UTC", "10:00 UTC - 11:30 UTC", "10:00 UTC-12:00 UTC", "10:00 UTC–11:00 UTC", "16:00 UTC - 18:00 UTC", "16:00 UTC - 5 December", "16:00 UTC+99"}) {
            assertTrue(range, describe(range, WINTER).contains("Zones in the text: from UTC to the time of the user add 2 hours.\n"));
        }
        assertTrue(describe("10:00am GMT-11:00am GMT", WINTER).contains("from GMT to the time of the user add 2 hours.\n"));
        assertTrue(describe("10:00 UTC - 11:30 CET", WINTER).contains("from CET to the time of the user add 1 hour"));
        assertTrue(describe("16:00 UTC\n-5 people", WINTER).contains("from UTC to the time of the user add 2 hours.\n"));
        assertTrue(describe("16:00 UTC + 3", WINTER).contains("from UTC+3 to the time of the user subtract 1 hour"));
        assertTrue(describe("16:00 UTC -5", WINTER).contains("from UTC-5 to the time of the user add 7 hours"));
        assertTrue(describe("16:00 UTC+0530", WINTER).contains("from UTC+0530 to the time of the user subtract 3 hours 30 minutes"));
    }

    @Test
    public void placesAreZones() {
        var berlin = TimeZone.getTimeZone("Europe/Berlin");
        for (var kyiv : new String[]{"о 18:00 за Києвом", "о 18:00 (Київ)", "18:00 (за Києвом)", "18:00 за київським часом", "18:00 по Киеву", "18:00 (Kyiv time)", "6 pm Kyiv time"}) {
            var text = TimeZones.describe(List.of(new TimeZones.Text(kyiv, WINTER)), WINTER, berlin, true, false);
            assertTrue(kyiv + ": " + text, text.contains(" to the time of the user subtract 1 hour"));
        }
        assertTrue(describe("18:00 за московським часом", WINTER).contains("from за московським часом to the time of the user subtract 1 hour"));
        assertTrue(describe("о 15:00 (за МСК)", WINTER).contains("from МСК to the time of the user subtract 1 hour"));
        assertTrue(describe("15:00 Мск", WINTER).contains("subtract 1 hour"));
        assertTrue(describe("8pm Eastern.", WINTER).contains("add 7 hours"));
        assertTrue(describe("9 am est", WINTER).contains("add 7 hours"));
        assertTrue(describe("18:00 за Гринвічем", WINTER).contains("add 2 hours"));
    }

    @Test
    public void differenceIsOfTheDateOfTheMessage() {
        var texts = List.of(new TimeZones.Text("16:00 UTC", SUMMER), new TimeZones.Text("17:00 UTC", WINTER), new TimeZones.Text("18:00 UTC", WINTER + 86400));
        assertTrue(TimeZones.describe(texts, WINTER, KYIV, false, false).contains("from UTC to the time of the user add 2 hours in the messages from 29 December 2026 to 30 December 2026, add 3 hours in the messages of 1 July 2026."));
        assertTrue(TimeZones.describe(texts.subList(0, 1), WINTER, KYIV, false, false).contains("from UTC to the time of the user add 3 hours."));
    }

    @Test
    public void changeOfTheClocksIsTold() {
        long october = 1792490400L; // 20 October 2026
        assertTrue(describe("30 жовтня о 16:00 UTC", october).contains("from UTC to the time of the user add 3 hours, but add 2 hours for a time after 24 October 2026.")
                || describe("30 жовтня о 16:00 UTC", october).contains("from UTC to the time of the user add 3 hours, but add 2 hours for a time after 25 October 2026."));
        assertTrue(describe("о 16:00 за мск", october).contains("add nothing, but subtract 1 hour for a time after"));
        assertFalse(describe("16:00 EST", WINTER).contains("but"));
    }

    @Test
    public void otherReadersAreNotTheUser() {
        var text = TimeZones.describe(List.of(new TimeZones.Text("4pm PST", WINTER)), WINTER, KYIV, false, true);
        assertTrue(text, text.contains("in the time of Europe/Kyiv and name this place there") && !text.contains("for the user,"));
    }

    @Test
    public void nothingToConvertInTheSameTime() {
        assertFalse(describe("9:00 EET", WINTER).contains("brackets"));
        assertEquals("", describeSmall("9:00 EET"));
        assertTrue(describe("9:00 EET, 9:00 UTC", WINTER).contains("brackets"));
    }

    @Test
    public void searchKnowsTheZone() {
        assertEquals("The time zone of the user is Europe/Kyiv, UTC+02:00. \n", TimeZones.describeQuestion("що було о 16:00", WINTER, KYIV));
        assertEquals("The time zone of the user is Europe/Kyiv, UTC+02:00. Zones in the question: from UTC to the time of the user add 2 hours.\n", TimeZones.describeQuestion("що писали після 16:00 UTC?", WINTER, KYIV));
    }

    @Test
    public void everyZoneIsNamedOnce() {
        var text = describe("10:00 PST, 11:00 PST, 12:00 EST", WINTER);
        assertTrue(text.indexOf("from PST") == text.lastIndexOf("from PST") && text.contains("from EST"));
    }

    @Test
    public void smallModelGetsOnlyWhatIsNamed() {
        assertEquals("", describeSmall("о 18:30"));
        assertTrue(describeSmall("4pm PST").contains("add 10 hours"));
    }
}

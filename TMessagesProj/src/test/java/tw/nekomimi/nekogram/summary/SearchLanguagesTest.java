package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class SearchLanguagesTest {

    private static List<List<String>> channels(Object... languagesAndCounts) {
        var channels = new ArrayList<List<String>>();
        for (int i = 0; i < languagesAndCounts.length; i += 2) {
            channels.addAll(Collections.nCopies((Integer) languagesAndCounts[i + 1], List.of((String) languagesAndCounts[i])));
        }
        return channels;
    }

    @Test
    public void jokeInAnotherLanguageIsNotTheLanguageOfTheChannel() {
        assertEquals(List.of("uk"), SearchLanguages.getMain(List.of("uk", "uk", "ja", "uk", "uk", "en")));
        // every post twice
        assertEquals(List.of("uk", "en"), SearchLanguages.getMain(List.of("uk", "en", "uk", "en")));
        // a bit of everything has no main one
        assertTrue(SearchLanguages.getMain(List.of("uk", "ru", "en", "de", "fr")).isEmpty());
        assertEquals(List.of("ja"), SearchLanguages.getMain(List.of("ja")));
    }

    @Test
    public void languageOfManyChannelsIsSearched() {
        assertEquals(List.of("uk", "ru"), SearchLanguages.choose("uk", channels("uk", 30, "ru", 12, "ja", 1, "en", 2)));
        // the answers are in a language that no channel writes in
        assertEquals(List.of("en", "uk", "ru"), SearchLanguages.choose("en", channels("uk", 30, "ru", 12)));
        // three of them are few among so many
        assertEquals(List.of("uk"), SearchLanguages.choose("uk", channels("uk", 50, "en", 3)));
        assertEquals(List.of("uk", "en"), SearchLanguages.choose("uk", channels("uk", 5, "en", 3)));
        // at most three, the ones of more channels
        assertEquals(List.of("uk", "ru", "en"), SearchLanguages.choose("uk", channels("de", 5, "uk", 5, "en", 6, "ru", 9)));
        assertEquals(List.of("uk"), SearchLanguages.choose("uk", List.of()));
    }

    @Test
    public void settingIsReadAndChanged() {
        assertTrue(SearchLanguages.parse(SearchLanguages.BY_CHANNELS).isEmpty());
        assertTrue(SearchLanguages.parse(SearchLanguages.ANSWER).isEmpty());
        assertEquals(List.of("uk", "ru"), SearchLanguages.parse("uk, ru,uk,"));
        assertEquals(List.of("uk", "ru", "en"), SearchLanguages.parse("uk,ru,en,de"));
        assertEquals("uk", SearchLanguages.toggle(SearchLanguages.ANSWER, "uk"));
        assertEquals("uk,ru", SearchLanguages.toggle("uk", "ru"));
        assertEquals("ru", SearchLanguages.toggle("uk,ru", "uk"));
        // without any it finds them itself again
        assertEquals(SearchLanguages.BY_CHANNELS, SearchLanguages.toggle("uk", "uk"));
        // there is no room for a fourth one
        assertEquals("uk,ru,en", SearchLanguages.toggle("uk,ru,en", "de"));
    }

    @Test
    public void shortPostSaysNothingAboutTheLanguage() {
        assertEquals("", SearchLanguages.getSample("🔥🔥 https://example.com/a/long/english/address/of/a/page @channel_name"));
        assertEquals("", SearchLanguages.getSample("Доброго ранку!"));
        var sample = SearchLanguages.getSample("Новий міст на Подолі відкриють у п'ятницю https://example.com/new-bridge-opens-on-friday #news");
        assertEquals("новий міст на подолі відкриють у п'ятницю", sample);
        assertTrue(SearchLanguages.getSample("слово ".repeat(200)).length() <= 200);
        assertFalse(SearchLanguages.getSample("слово ".repeat(200)).isEmpty());
    }

    @Test
    public void knownLanguagesAreKeptForTheNextStart() {
        long day = 24 * 60 * 60 * 1000L;
        var known = new SearchLanguages.Known(1_000_000 + day, "uk", List.of("uk", "ru"));
        assertEquals(known, SearchLanguages.Known.read(known.write()));
        assertTrue(known.isValid(1_000_000, day, "uk"));
        assertFalse(known.isValid(1_000_000 + day, day, "uk"));
        // the answers are in another language now
        assertFalse(known.isValid(1_000_000, day, "en"));
        // the clock has been set back
        assertFalse(known.isValid(1_000_000 - day, day, "uk"));
        for (var text : new String[]{null, "", "1;uk", "x;uk;uk,ru", "1;uk;", "1;uk;ru;3"}) {
            assertNull(text, SearchLanguages.Known.read(text));
        }
    }
}

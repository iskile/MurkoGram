package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class FewerWordsTest {

    // invented posts, two of them about one accident
    private static final String RUSSIAN = "В Киеве повреждены витрины музея садовых инструментов после прорыва. Минимум четыре посетителя промокли при прорыве в музейном центре в Киеве. "
            + "По предварительным данным, причиной прорыва в подвальном этаже стали замерзшие радиаторы.";
    private static final String UKRAINIAN = "Унаслідок прориву в музейному центрі на набережній в Києві промокли четверо людей, усіх зігріли. "
            + "Попередньо, прорив стався через поломку радіаторів у нижній залі.";
    private static final String OTHER_NEWS = "Унаслідок сильної зливи у Києві є четверо промоклих.";

    // what a model could make of a question about this accident
    private static final List<String> SEARCHES = List.of("прорив радіаторів Київ", "прорыв радиаторов Киев", "поломка музейний центр", "поломка музейный центр",
            "прорив четверо промоклих", "прорыв четверо промокших");

    // Telegram cuts the endings off as Russian ones, whatever the language is; these are enough for the texts above
    private static final String[] ENDINGS = {"вшихся", "вшиеся", "ившие", "авших", "ыми", "ами", "ого", "ому", "ные", "ный", "ном", "ным", "ной", "ую", "ых", "ый", "ой", "ом", "ов", "ев", "ам", "ах", "ы", "и", "а", "е", "у", "о"};

    private static String getStem(String word) {
        for (var ending : ENDINGS) {
            if (word.endsWith(ending) && word.length() > ending.length() + 1) {
                return word.substring(0, word.length() - ending.length());
            }
        }
        return word;
    }

    private static Set<String> getStems(String text) {
        var stems = new HashSet<String>();
        for (var word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            stems.add(getStem(word));
        }
        return stems;
    }

    private static boolean finds(String search, String post) {
        return getStems(post).containsAll(getStems(search));
    }

    @Test
    public void onePostIsNotFoundBecauseOfOneWordTooMany() {
        assertTrue(SEARCHES.stream().noneMatch(search -> finds(search, RUSSIAN)));
        var fewer = new FewerWords();
        for (var search : SEARCHES) {
            fewer.add(search, (int) List.of(RUSSIAN, UKRAINIAN, OTHER_NEWS).stream().filter(post -> finds(search, post)).count());
        }
        var instead = fewer.take(6, SEARCHES);
        assertEquals(6, instead.size());
        assertTrue(instead.toString(), instead.stream().anyMatch(search -> finds(search, RUSSIAN)));
        assertTrue(instead.toString(), instead.stream().anyMatch(search -> finds(search, UKRAINIAN)));
    }

    @Test
    public void twoWordsAtATime() {
        assertEquals(List.of("рух мостом", "рух Подолі", "мостом Подолі"), FewerWords.get("рух мостом Подолі"));
        assertEquals(List.of("рух мостом"), FewerWords.get("рух через мостом"));
        assertEquals(List.of(), FewerWords.get("рух мостом"));
        assertEquals(List.of(), FewerWords.get("Moldelectrica"));
        assertEquals(List.of(), FewerWords.get(""));
        // a word that is there twice is no pair
        assertEquals(List.of(), FewerWords.get("міст, Міст Міністри"));
    }

    @Test
    public void townHasAnotherForm() {
        assertEquals(List.of("прорив Києві"), FewerWords.get("прорив Київ"));
        assertEquals(List.of("прорыв радиаторов", "прорыв Киеве", "радиаторов Киеве"), FewerWords.get("прорыв радиаторов Киев"));
        assertEquals(List.of(), FewerWords.get("прорив Києві"));
        assertEquals(List.of(), FewerWords.get("Київ"));
    }

    @Test
    public void surnameStaysAsItIs() {
        assertEquals(List.of("ведущий Юрий", "ведущий Николаев", "Юрий Николаев"), FewerWords.get("ведущий Юрий Николаев"));
        assertEquals(List.of("прорыв Николаеве"), FewerWords.get("прорыв Николаев"));
        assertEquals(List.of("Харькове Николаеве"), FewerWords.get("Харьков Николаев"));
    }

    @Test
    public void prepositionIsNoName() {
        assertEquals(List.of("Києві прорив"), FewerWords.get("В Києві великий прорив").subList(1, 2));
        assertEquals(List.of("Подолі міст"), FewerWords.get("За Подолі міст"));
        assertEquals(List.of("Брюс Лі", "Брюс фільм", "Лі фільм"), FewerWords.get("Брюс Лі фільм"));
    }

    @Test
    public void sameSearchIsNotMadeAgain() {
        // Telegram leaves out what is between the words
        assertEquals(List.of(), FewerWords.get("завод «Азовсталь"));
        assertEquals(List.of(), FewerWords.get("Івано-Франківськ"));
        assertEquals(List.of(), FewerWords.get("міст на Подолі"));
        var fewer = new FewerWords();
        fewer.add("прорив бізнес центрі", 0);
        assertEquals(List.of("прорив бізнес", "прорив центрі"), fewer.take(12, List.of("У бізнес-центрі")));
    }

    @Test
    public void hyphenStandsBetweenTwoWords() {
        assertEquals(List.of("прорив бізнес", "прорив центрі", "бізнес центрі"), FewerWords.get("прорив бізнес-центрі"));
        assertEquals(List.of(), FewerWords.get("ракети Х-59"));
        assertEquals(List.of("ракети Х-59", "ракети завод", "Х-59 завод"), FewerWords.get("ракети Х-59 завод"));
        assertEquals(List.of("полонених 350", "полонених ЄС", "350 ЄС"), FewerWords.get("полонених 350 ЄС"));
    }

    @Test
    public void onlyWhatHasFoundLittleIsLookedForAgain() {
        var fewer = new FewerWords();
        // two times, two posts in each
        fewer.add("новий міст Подолі", 2);
        fewer.add("новий міст Подолі", 2);
        fewer.add("рух мостом Подолі", 0);
        fewer.add("рух мостом Подолі", 1);
        assertEquals(List.of("рух мостом", "рух Подолі", "мостом Подолі"), fewer.take(12, List.of("новий міст Подолі", "рух мостом Подолі")));
        assertEquals(List.of(), fewer.take(12, List.of()));
    }

    @Test
    public void searchesTakeTurnsAndAreNotRepeated() {
        var fewer = new FewerWords();
        fewer.add("рух мостом Подолі", 0);
        fewer.add("прорив офісі Києві", 0);
        assertEquals(List.of("прорив офісі", "рух Подолі", "прорив Києві"), fewer.take(3, List.of("Мостом рух")));
    }

    @Test
    public void nothingIsLeftToTryAfterwards() {
        for (var search : List.of("прорив радіаторів Київ", "прорыв бизнес-центре Киев", "Івано-Франківськ міст для людей", "ЄС США 5 «Нова пошта» Львів")) {
            for (var words : FewerWords.get(search)) {
                assertEquals(words, List.of(), FewerWords.get(words));
                assertFalse(words, words.startsWith(" "));
            }
        }
        var fewer = new FewerWords();
        fewer.add("прорив радіаторів Київ", 0);
        var made = new ArrayList<>(fewer.take(12, List.of()));
        made.forEach(words -> fewer.add(words, 0));
        assertEquals(List.of(), fewer.take(12, made));
    }

    @Test
    public void mainWordsAreInMostOfTheSearches() {
        var searches = List.of("тривога Київська", "тревога Киевская", "повітряна тривога", "воздушная тревога", "відбій тривоги", "ракетна небезпека");
        assertEquals(List.of("тривога", "тревога"), FewerWords.getMain(searches, searches, 3));
        // it has been looked for
        assertEquals(List.of("тревога"), FewerWords.getMain(searches, List.of("Тривога"), 1));
        // the forms of a short word
        assertEquals(List.of("піца"), FewerWords.getMain(List.of("піца Вінниця", "доставка піци", "замовити піцу"), List.of(), 3));
    }

    @Test
    public void oneSearchHasOnlyItsOwnWords() {
        assertEquals(List.of("новий", "міст"), FewerWords.getMain(List.of("новий міст на 5 км"), List.of(), 3));
        assertEquals(List.of(), FewerWords.getMain(List.of("новий міст", "рух авто"), List.of(), 3));
        assertEquals(List.of(), FewerWords.getMain(List.of(), List.of(), 3));
    }
}

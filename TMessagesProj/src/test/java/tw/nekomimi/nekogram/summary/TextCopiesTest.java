package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class TextCopiesTest {

    private static final String POST = "Новий міст на Подолі відкриють у п'ятницю\nРух трамваїв №12 і №19 відновлять того ж дня, повідомила мерія. Пішоходів пустять з 9:00.";

    @Test
    public void wordsAreWithoutLinksAndNames() {
        assertEquals(List.of("новий", "міст", "дивись", "12"), TextCopies.getWords("Новий міст! дивись: https://t.me/a/1 @channel #місто №12 🔥"));
        assertTrue(TextCopies.getWords("🔥 https://example.com @me").isEmpty());
    }

    @Test
    public void queriesAreTheHeadlineTheMiddleAndTheRareWords() {
        var queries = TextCopies.getQueries("⚡️⚡️\n" + POST);
        assertEquals("новий міст на подолі відкриють у п'ятницю", queries.get(0));
        assertEquals(3, queries.size());
        assertTrue(queries.get(2), queries.get(2).contains("відновлять"));
        for (var query : queries) {
            assertTrue(query, query.split(" ").length <= 7);
        }
    }

    @Test
    public void shortTextIsSearchedAsItIs() {
        assertEquals(List.of("добрий ранок"), TextCopies.getQueries("Добрий ранок!"));
        assertTrue(TextCopies.getQueries("🔥").isEmpty());
        assertTrue(TextCopies.getQueries("").isEmpty());
    }

    @Test
    public void editedCopyIsACopy() {
        assertTrue(TextCopies.isCopy(POST, POST));
        assertTrue(TextCopies.isCopy(POST, "❗️" + POST.toUpperCase() + "\n\nПідписатися: https://t.me/news"));
        // a part of it
        assertTrue(TextCopies.isCopy(POST, "Новий міст на Подолі відкриють у п'ятницю"));
        assertTrue(TextCopies.isCopy(POST, POST.replace("мерія", "міська рада")));
    }

    @Test
    public void otherPostsAreNotCopies() {
        assertFalse(TextCopies.isCopy(POST, "На Подолі у п'ятницю новий міст перекриють для руху трамваїв через ремонт, повідомила мерія міста"));
        assertFalse(TextCopies.isCopy(POST, ""));
        assertFalse(TextCopies.isCopy("", ""));
        assertFalse(TextCopies.isCopy("Новий міст", "Новий міст на Подолі"));
        assertTrue(TextCopies.isCopy("Новий міст", "новий міст!"));
    }

    @Test
    public void copiesAreGrouped() {
        assertEquals(List.of(List.of(0, 2), List.of(1), List.of(3)), TextCopies.group(List.of(POST, "Опалення вмикають 15 жовтня у всіх районах", POST + " Деталі тут", "🔥")));
        assertTrue(TextCopies.group(List.of()).isEmpty());
        // the second one says more
        assertEquals(2, TextCopies.group(List.of(POST, POST + " " + "Рух відкрили після двох років ремонту, на урочистостях були будівельники й мешканці району, а перший автобус пройшов уже опівдні. Вантажівкам поки що їхати не можна, про це попереджають знаки з обох боків річки. ".repeat(2))).size());
    }

    @Test
    public void newerNumbersMakeItAnotherNews() {
        assertTrue(TextCopies.hasOtherNumbers("Поранено 5 людей, 2 дітей", "Поранено 23 людини, 2 дітей"));
        assertFalse(TextCopies.hasOtherNumbers("Поранено 5 людей", "Вже 5 людей поранено!"));
    }
}

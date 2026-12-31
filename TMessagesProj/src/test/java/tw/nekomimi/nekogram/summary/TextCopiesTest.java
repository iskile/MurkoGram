package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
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

    private static final int HOUR = 60 * 60;

    private static TextCopies.Post post(String text, long channel, int date) {
        return new TextCopies.Post(text, channel, date);
    }

    /** Of other channels, at the same time. */
    private static List<List<Integer>> group(String... texts) {
        var posts = new ArrayList<TextCopies.Post>();
        for (var text : texts) {
            posts.add(post(text, posts.size() + 1, HOUR));
        }
        return TextCopies.group(posts);
    }

    @Test
    public void copiesAreGrouped() {
        assertEquals(List.of(List.of(0, 2), List.of(1), List.of(3)), group(POST, "Опалення вмикають 15 жовтня у всіх районах", POST + " Деталі тут", "🔥"));
        assertTrue(group().isEmpty());
        // the second one says more
        assertEquals(2, group(POST, POST + " " + "Рух відкрили після двох років ремонту, на урочистостях були будівельники й мешканці району, а перший автобус пройшов уже опівдні. Вантажівкам поки що їхати не можна, про це попереджають знаки з обох боків річки. ".repeat(2)).size());
    }

    @Test
    public void channelDoesNotCopyItself() {
        var alerts = new ArrayList<TextCopies.Post>();
        for (int i = 0; i < 3; i++) {
            alerts.add(post("🔴 Київський район — повітряна тривога!\nЧервоний рівень\n\n#Київський_район", 1, i * 5 * HOUR));
            alerts.add(post("🟢 Київський район — відбій повітряної тривоги!\n\n#Київський_район", 1, i * 5 * HOUR + HOUR));
        }
        assertEquals(6, TextCopies.group(alerts).size());
        // the same words below two news
        String end = " Підписуйтесь на наш канал, надсилайте новини нашому боту та читайте нас також на сайті і в застосунку";
        assertEquals(2, TextCopies.group(List.of(post("У Львові відкрили міст." + end, 1, 0), post("У Києві подорожчав проїзд." + end, 1, 60))).size());
    }

    @Test
    public void everyTimeHasItsCopies() {
        // three channels, twice: the newest first, as the search gives them
        var posts = List.of(post(POST, 3, 9 * HOUR), post(POST, 1, 8 * HOUR), post(POST, 2, 2 * HOUR), post(POST, 3, HOUR + HOUR / 2), post(POST, 1, HOUR));
        assertEquals(List.of(List.of(0, 1), List.of(2, 3, 4)), TextCopies.group(posts));
    }

    @Test
    public void whatAChannelRepeatsIsATemplate() {
        String alert = "Увага! %s: оголошено повітряну тривогу! Усіх просимо негайно пройти до найближчого укриття та залишатися там до відбою. Не ігноруйте сигнал";
        var towns = List.of("Київ", "Вінниця", "Одеса");
        var posts = new ArrayList<TextCopies.Post>();
        for (int channel = 1; channel <= 3; channel++) {
            for (int i = 0; i < 3; i++) {
                posts.add(post(String.format(alert, towns.get(i)), channel, channel * 100 + i * 20));
            }
        }
        // every town with its own copies, though all of them look like each other
        assertEquals(List.of(List.of(0, 3, 6), List.of(1, 4, 7), List.of(2, 5, 8)), TextCopies.group(posts));
        // nobody has repeated it: two channels tell the same news in nearly the same words, hours later too
        assertEquals(1, TextCopies.group(List.of(post(POST, 1, 0), post(POST + " Деталі", 2, 7 * HOUR))).size());
    }

    @Test
    public void newsStaysOneWhenItsChannelWritesAgain() {
        String news = "Внаслідок удару по Запоріжжю поранено %s людей, пошкоджено дев'ятиповерхівку та дитячий садок, рятувальники розбирають завали біля будинку, %s";
        var posts = new ArrayList<TextCopies.Post>();
        for (int channel = 1; channel <= 9; channel++) {
            posts.add(post(String.format(news, "5", "повідомляє джерело" + channel), channel, channel * 60));
        }
        posts.add(post(String.format(news, "23", "повідомляє джерело4"), 4, 5 * HOUR));
        // the update is read on its own, and the copies of the others are still copies
        assertEquals(List.of(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8), List.of(9)), TextCopies.group(posts));
        // the newest one first
        Collections.reverse(posts);
        assertEquals(List.of(List.of(0), List.of(1, 2, 3, 4, 5, 6, 7, 8, 9)), TextCopies.group(posts));
    }

    @Test
    public void sameNewsIsFoundHoweverOftenItIsTold() {
        String news = "Внаслідок удару по Запоріжжю поранено %d людей, пошкоджено дев'ятиповерхівку та дитячий садок, рятувальники розбирають завали";
        var posts = List.of(post(String.format(news, 5), 2, 100), post("Рух на мосту відновлено", 2, 200), post(String.format(news, 23), 2, 3 * HOUR));
        assertEquals(List.of(0, 2), TextCopies.findSame(String.format(news, 5), posts));
        assertEquals(List.of(1), TextCopies.findSame("Рух на мосту відновлено!", posts));
        assertTrue(TextCopies.findSame("🔥", List.of(post("🔥", 1, 0))).isEmpty());
    }

    @Test
    public void manyLongPostsAreComparedQuickly() {
        var random = new java.util.Random(1);
        var posts = new ArrayList<TextCopies.Post>();
        for (int i = 0; i < 1000; i++) {
            var text = new StringBuilder();
            for (int j = 0; j < 120; j++) {
                text.append("слово").append(random.nextInt(5000)).append(' ');
            }
            posts.add(post(text.toString(), i, i));
            posts.add(post(text + "ще", i + 1, i + 60));
        }
        long start = System.nanoTime();
        assertEquals(1000, TextCopies.group(posts).size());
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5000);
    }

    @Test
    public void shortPostIsACopyOnlyWithTheSameWords() {
        assertEquals(2, group("🟢 Київ — відбій повітряної тривоги", "🟢 Вінницький район — відбій повітряної тривоги").size());
        assertEquals(2, group("Рух на Южному мосту призупинено", "Рух на Южному мосту відновлено").size());
        assertEquals(1, group("🟢 Київ — відбій повітряної тривоги", "Київ: відбій повітряної тривоги! @kyiv").size());
        // the next alert, by a channel that has slept through the first one
        assertEquals(1, TextCopies.group(List.of(post("Повітряна тривога!", 1, 0), post("Повітряна тривога", 2, HOUR))).size());
        assertEquals(2, TextCopies.group(List.of(post("Повітряна тривога!", 1, 0), post("Повітряна тривога", 2, HOUR + 1))).size());
        // longer news come to others in the evening too
        assertEquals(1, TextCopies.group(List.of(post(POST, 1, 0), post(POST, 2, 9 * HOUR))).size());
    }

    @Test
    public void newerNumbersMakeItAnotherNews() {
        assertTrue(TextCopies.hasOtherNumbers("Поранено 5 людей, 2 дітей", "Поранено 23 людини, 2 дітей"));
        assertFalse(TextCopies.hasOtherNumbers("Поранено 5 людей", "Вже 5 людей поранено!"));
    }
}

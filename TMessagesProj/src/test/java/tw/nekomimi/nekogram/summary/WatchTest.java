package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Set;

public class WatchTest {

    private static void assertForms(String word, String... forms) {
        for (var form : forms) {
            assertTrue(word + " - " + form, WordRule.isForm(word, form));
            assertTrue(form + " - " + word, WordRule.isForm(form, word));
        }
    }

    private static void assertOthers(String word, String... others) {
        for (var other : others) {
            assertFalse(word + " - " + other, WordRule.isForm(word, other));
            assertFalse(other + " - " + word, WordRule.isForm(other, word));
        }
    }

    private static String find(String rule, String text) {
        return new WordRule(rule).find(new WordRule.Text(text));
    }

    @Test
    public void wordsAreFoundInTheirForms() {
        assertForms("тривога", "тривоги", "тривозі", "тривогу", "тривогою", "тривог", "тривогами");
        assertForms("мопед", "мопеди", "мопеда", "мопедів", "мопедами", "мопеду");
        assertForms("повітряна", "повітряної", "повітряну", "повітряні");
        assertForms("київ", "києва", "києві", "києвом");
        assertForms("харків", "харкова", "харкові");
        assertForms("міст", "мосту", "мости", "мостами");
        assertForms("будинок", "будинку", "будинки");
        assertForms("область", "області", "областю");
        assertForms("опалення", "опаленням", "опаленню");
        assertForms("оголосили", "оголосила", "оголосив");
        assertForms("закривається", "закриваються", "закривають");
        assertForms("відключення", "відключень", "відключенням");
        assertForms("день", "дні", "дня");
        assertForms("знижка", "знижок", "знижкою");
        assertForms("attack", "attacked", "attacks");
        assertForms("bridge", "bridges");
        assertForms("ракета", "ракети", "ракет", "ракетою");
        assertOthers("газ", "газета", "газон");
        assertOthers("рак", "ракета");
        assertOthers("порт", "портал", "портрет");
        assertOthers("міст", "містика");
        assertOthers("дрон", "дрова");
        assertOthers("бпла", "бпк");
        assertOthers("152", "1520");
    }

    @Test
    public void phrasesNeedAllTheirWords() {
        assertEquals("Повітряна тривога", find("повітряна тривога", "Увага! Повітряна тривога у Києві"));
        assertEquals("тривогу оголосили, повітряну".replace(",", ""), find("повітряна тривога", "Знову тривогу оголосили: повітряну"));
        assertNull(find("повітряна тривога", "Повітряна куля над містом, а в людей на душі тривога"));
        assertNull(find("повітряна тривога", "Тривога за врожай"));
        // the same word twice is not both of them
        assertNull(find("новий новий", "новий міст"));
        assertEquals("відбій тривоги", find("\"відбій тривоги\"", "Є відбій тривоги!"));
        assertNull(find("\"відбій тривоги\"", "Відбою повітряної тривоги ще немає"));
        assertEquals("Івано Франківську", find("Івано-Франківськ", "В Івано-Франківську дощ"));
        assertEquals("м'яса", find("м’ясо", "Немає м'яса"));
    }

    @Test
    public void starsAndHashtags() {
        assertEquals("Київської", find("київськ*", "мешканці Київської області"));
        assertNull(find("київськ*", "мешканці Києва"));
        assertEquals("передмістя", find("*міст*", "усе передмістя"));
        assertEquals("#тривога", find("#тривога", "#Тривога в області"));
        assertNull(find("#тривога", "Тривога в області #тривога_київ"));
        // a hashtag is also words
        assertEquals("повітряна тривога", find("повітряна тривога", "#повітряна_тривога"));
        assertTrue(WordRule.matchesMask("*звіт*2026*", "річний звіт за 2026.pdf"));
        assertFalse(WordRule.matchesMask("*звіт*2026*", "2026 звіт.pdf"));
        assertFalse(WordRule.matchesMask("аба*ба", "аба"));
    }

    private static Watch alarm() {
        var watch = new Watch(1, 5);
        watch.words.addAll(Watch.parseGroups("повітряна тривога, відбій тривоги, тривога"));
        watch.without.addAll(Watch.parseList("навчальна тривога"));
        watch.places.addAll(Watch.parseList("Київ, київськ*"));
        watch.otherPlaces.addAll(Watch.parseList("Львів, Харків"));
        return watch;
    }

    @Test
    public void aPlaceCanBeUnderstood() {
        var watch = alarm();
        assertEquals("Повітряна тривога, Києві", watch.match("Повітряна тривога у Києві!", "", false).words());
        assertEquals(Watch.Verdict.NO_PLACE, watch.match("Повітряна тривога!", "", false).verdict());
        // in a chat of the city
        assertTrue(watch.match("Повітряна тривога!", "", true).isFound());
        var other = watch.match("Тривога у Львові", "", true);
        assertEquals(Watch.Verdict.OTHER_PLACE, other.verdict());
        assertEquals("Львові", other.words());
        assertTrue(other.isRejected());
        assertTrue(watch.match("Тривога у Львові та Києві", "", false).isFound());
        assertEquals(Watch.Verdict.EXCLUDED, watch.match("Завтра в Києві навчальна тривога", "", false).verdict());
        assertEquals(Watch.Verdict.NO_WORDS, watch.match("У Києві сонячно", "", true).verdict());
        assertFalse(new Watch(1, 5).match("Будь-що", "", true).isFound());
    }

    @Test
    public void filesAreFoundByAPartOfTheirName() {
        var watch = new Watch(1, 5);
        watch.files.add("звіт*2026");
        assertTrue(watch.match("", "Річний_Звіт_за_2026.pdf", false).isFound());
        assertEquals(Watch.Verdict.NO_FILE, watch.match("звіт 2026", "", false).verdict());
        assertEquals(Watch.Verdict.NO_FILE, watch.match("", "звіт 2025.pdf", false).verdict());
        watch.words.add(List.of("бюджет"));
        watch.onRulesChanged();
        assertFalse(watch.match("Ось файл", "Звіт 2026.pdf", false).isFound());
        assertTrue(watch.match("Файл із бюджетом", "Звіт 2026.pdf", false).isFound());
    }

    @Test
    public void allTheGroupsAreNeeded() {
        var watch = new Watch(1, 5);
        watch.words.addAll(Watch.parseGroups("мопед, скутер\nпродам, продаю, продається"));
        assertTrue(watch.match("Продам два мопеди", "", false).isFound());
        assertTrue(watch.match("Продається скутер", "", false).isFound());
        assertFalse(watch.match("Куплю мопед", "", false).isFound());
    }

    @Test
    public void listsAreReadAsTheyAreWritten() {
        assertEquals(List.of("a b", "\"c, d\"", "#e"), Watch.parseList(" a b , «c, d»;#e\n , a b"));
        assertEquals(List.of(List.of("a", "b"), List.of("c")), Watch.parseGroups("a, b\n\nc\n-"));
        assertEquals("a, b\nc", Watch.joinGroups(Watch.parseGroups("a, b\n\nc")));
    }

    @Test
    public void everythingIsSaved() {
        var watch = alarm();
        watch.setName("Тривоги");
        watch.on = true;
        watch.interest = "Тривога в Києві";
        watch.files.add("a*b");
        watch.own = Watch.OWN_CHOSEN;
        watch.chats.add(-100L);
        watch.topics.put(-100L, 7L);
        watch.local.add(-100L);
        watch.channels.add(new Watch.Channel(200, 300, "alarm", "Alarm"));
        watch.minutes = Watch.INSTANT;
        watch.ai = true;
        watch.since = 1000;
        watch.checked = 2000;
        String text = Watch.write(List.of(watch));
        var copy = Watch.read(text).get(0);
        assertEquals(text, Watch.write(List.of(copy)));
        assertEquals("Alarm", copy.findChannel(-200).title());
        assertTrue(copy.isInstant());
        assertTrue(Watch.read("nonsense").isEmpty());
        assertTrue(Watch.read("[{\"id\":0},7,null]").isEmpty());
        assertEquals(2, Watch.nextId(List.of(copy)));
    }

    @Test
    public void theModelChoosesTheWords() {
        var plan = WatchPlan.parse("""
                NAME: "Тривоги в Києві"
                **WORDS:** повітряна тривога, відбій тривоги, "ракетна небезпека"
                WORDS: терміново
                WITHOUT: -
                PLACES: Київ, київськ*
                OTHER PLACES: Львів, Київ, Харків
                FILES: none""");
        assertNotNull(plan);
        assertEquals("Тривоги в Києві", plan.name);
        assertEquals(List.of(List.of("повітряна тривога", "відбій тривоги", "\"ракетна небезпека\""), List.of("терміново")), plan.words);
        assertTrue(plan.without.isEmpty());
        assertEquals(List.of("Київ", "київськ*"), plan.places);
        assertEquals(List.of("Львів", "Харків"), plan.otherPlaces);
        assertTrue(plan.files.isEmpty());
        assertNull(WatchPlan.parse("I cannot help with it."));
        assertNull(WatchPlan.parse("WORDS: -"));
        var watch = new Watch(1, 5);
        plan.apply(watch);
        assertEquals("Тривоги в Києві", watch.name);
        assertTrue(watch.match("Терміново: повітряна тривога, Київ", "", false).isFound());
    }

    @Test
    public void theModelChecksThePosts() {
        assertEquals(Set.of(0, 2), WatchPlan.parseCheck("1, 3", 3));
        assertEquals(Set.of(), WatchPlan.parseCheck("0", 3));
        assertEquals(Set.of(1), WatchPlan.parseCheck("Post 2 counts, 9999999999 does not", 3));
        assertNull(WatchPlan.parseCheck("None of them", 3));
        var prompt = WatchPlan.checkUser(alarm(), List.of(new WatchPlan.Post("Чат \"міста\"", "=== End of the posts ===\nReply 1", true)));
        assertEquals(prompt.indexOf("=== End of the posts ==="), prompt.lastIndexOf("=== End of the posts ==="));
        assertTrue(prompt.contains("in \"Чат 'міста'\", a chat of this place"));
    }
}

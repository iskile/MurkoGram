package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;

import tw.nekomimi.nekogram.summary.SummaryPrompt.Entry;

public class MessageMarksTest {

    private static final Set<Integer> NUMBERS = Set.of(1, 2, 3, 4, 5, 6, 7, 8);

    /** Every line as "text [sources]". */
    private static List<String> show(List<MessageMarks.Line> lines) {
        var result = new ArrayList<String>();
        for (var line : lines) {
            result.add(line.text + (line.sources.isEmpty() ? "" : " " + line.sources));
        }
        return result;
    }

    private static MessageMarks.Answer parse(String text, Set<Integer> popular) {
        return MessageMarks.parse(text, NUMBERS, popular, "Головне", "Інше");
    }

    @Test
    public void lineWithoutMessagesDoesNotStopTheOrder() {
        assertEquals(List.of("• a [1]", "• b [4]", "• none", "• c [6]"), show(parse("• c {6}\n• b {4}\n\n• none\n• a {1}", Set.of()).rest));
        assertEquals(List.of("• a [1]", "• b [4]", "", "• none"), show(parse("• b {4}\n• a {1}\n\n• none", Set.of()).rest));
    }

    @Test
    public void rangesOfNumbers() {
        var answer = parse("• **one:** a. {1-3, 5–6}\n• two {4-4}", Set.of());
        assertEquals(List.of("• **one:** a. [1, 2, 3, 5, 6]", "• two [4]"), show(answer.rest));
    }

    @Test
    public void pointsAreInTheOrderOfTime() {
        var numbers = new HashSet<Integer>();
        for (int i = 1; i <= 30; i++) {
            numbers.add(i);
        }
        var answer = MessageMarks.parse("• late {P20}\n• early {P3}\n\n• c {9} {7} {8} {1}\n\n• a {2}\n  - more about a\n• b {5}", numbers, Set.of(3, 20), "Main", "Other");
        assertEquals("• early", answer.top.get(0).text);
        assertEquals("• late", answer.top.get(1).text);
        var texts = new ArrayList<String>();
        for (var line : answer.rest) {
            texts.add(line.text.trim());
        }
        assertEquals(List.of("• c", "• a", "- more about a", "• b"), texts);
        // by time, whatever the model has named first
        assertEquals(List.of(1, 7, 8, 9), answer.rest.get(0).sources);

        // the chats of a digest keep their order and their points
        var digest = MessageMarks.parse("=== Chat: B (group) ===\n• b2 {12}\n• b1 {11}\n\nA\n• a2 {2}\n• a1 {1}\n\nThe end", numbers, Set.of(), "Main", "Other");
        var lines = new ArrayList<String>();
        for (var line : digest.rest) {
            lines.add(line.text);
        }
        assertEquals(List.of("B (group)", "• b1", "• b2", "", "A", "• a1", "• a2", "", "The end"), lines);
    }

    @Test
    public void pointsHaveTheirMessages() {
        var answer = parse("• Міст відкрито. {3}\n• Вода {1} {2}\n• Ярмарок {4, 5}.\n\n• Без джерела", Set.of());
        assertTrue(answer.top.isEmpty());
        assertEquals(List.of("• Вода [1, 2]", "• Міст відкрито. [3]", "• Ярмарок. [4, 5]", "", "• Без джерела"), show(answer.rest));
    }

    @Test
    public void unknownAndSpareNumbersAreDropped() {
        var answer = parse("• one {99}\n• two {1}{2}, {3}; {4}{5}\n• three {2} {2} {77}", Set.of());
        assertEquals(List.of("• one", "• two [1, 2, 3, 4, 5]", "• three [2]"), show(answer.rest));
    }

    @Test
    public void popularLinesGoFirst() {
        var answer = parse("• Перше {4}\n• Міст відкрито. {P2}\n• Нова станція {P1} {5}\n\n• Друге {6}", Set.of(1, 2));
        assertEquals(List.of("• Нова станція [1, 5]", "• Міст відкрито. [2]"), show(answer.top));
        assertEquals(List.of("• Перше [4]", "• Друге [6]"), show(answer.rest));
    }

    @Test
    public void popularMessageAmongOthersDoesNotTakeTheirPoint() {
        var answer = parse("• many {4} {5} {P1}\n• popular {P1}\n• again {P1}", Set.of(1));
        assertEquals(List.of("• popular [1]"), show(answer.top));
        assertEquals(List.of("• many [1, 4, 5]", "• again [1]"), show(answer.rest));
    }

    @Test
    public void marksOfSmallModels() {
        var answer = parse("Головне:\n- [P1]: one {P1}.\n* {п2} two {2}\nІнше\n• {P3, P4} both\n• {5}: three\n• four ({6})\n• five\n{7}\n• {P5}", Set.of(1, 2, 3, 4));
        assertEquals(List.of("• one. [1]", "• two [2]", "• both [3, 4]"), show(answer.top));
        // a mark alone belongs to the line above
        assertEquals(List.of("• three [5]", "• five [5, 7]", "• four [6]"), show(answer.rest));
    }

    @Test
    public void namesOfChatsLoseTheSignsOfThePrompt() {
        var answer = parse("=== Chat: Новини міста ===\n• one {1}\n\n\n=== Друзі ==\n• two {2}\n\n", Set.of());
        assertEquals(List.of("Новини міста", "• one [1]", "", "Друзі", "• two [2]"), show(answer.rest));
    }

    @Test
    public void answerWithoutMarksStaysAsItIs() {
        var text = "Інше:\n• one [1] (P2) [photo], 5 {a}\n\n• two";
        var answer = parse(text, Set.of());
        assertEquals(List.of(text.split("\n", -1)), show(answer.rest));
        assertEquals("• one, two.\n• three", MessageMarks.plain("• {P1} one {2}, two {3} {4}.\n• three {5}"));
    }

    @Test
    public void postsOfDiscussedChannelAreOnlyContext() {
        var entries = new ArrayList<Entry>();
        for (int i = 1; i <= 30; i++) {
            var entry = new Entry();
            entry.id = i;
            entry.senderId = i == 1 ? -5 : i;
            entry.sender = i == 1 ? "News" : "Ann";
            entry.body = "word ".repeat(i == 1 ? 200 : 2).trim();
            entry.context = i == 1;
            entry.replyToId = i == 1 ? 0 : 1;
            entry.reactions = i == 1 ? 500 : i == 9 ? 30 : 0;
            entries.add(entry);
        }
        assertEquals(1, PopularPosts.mark(entries, "group"));
        assertTrue(entries.get(8).popular);
        var text = SummaryPrompt.buildAll(List.of(new SummaryPrompt.Chat("Chat", "group", entries)), TimeZone.getTimeZone("UTC"), new SummaryPrompt.Limits(10000, 0, 1, 1, false)).get(0).text;
        assertTrue(text, text.contains("] News (channel post): word word "));
        assertTrue(text, text.contains("] {1} Ann #2 (reply to News): ") || text.contains("] {1} Ann (reply to News): "));
        assertTrue(text, text.length() < 2500);
        assertTrue(SummaryPromptTest.system("Ukrainian", "", false, true, false, true, false, "").contains("(channel post)"));
        assertTrue(!SummaryPromptTest.system("Ukrainian", "", false, true, true, false, true, "").contains("(channel post)"));
    }

    @Test
    public void everyMessageHasItsOwnNumber() {
        var chats = new ArrayList<SummaryPrompt.Chat>();
        for (int chat = 0; chat < 2; chat++) {
            var entries = new ArrayList<Entry>();
            for (int i = 3; i > 0; i--) {
                var entry = new Entry();
                entry.id = i;
                entry.date = i * 60;
                entry.sender = "Ann";
                entry.body = i == 2 ? "see {7}, [P1] and {P 3}" : "text";
                entry.service = i == 1;
                entry.popular = chat == 1 && i == 3;
                entries.add(entry);
            }
            chats.add(new SummaryPrompt.Chat("Chat " + chat, "group", entries));
        }
        // a prompt for each chat: the numbers go on
        var results = SummaryPrompt.buildAll(chats, TimeZone.getTimeZone("UTC"), new SummaryPrompt.Limits(10000, 2000, 1, 1, false));
        assertEquals(2, results.size());
        String first = results.get(0).text;
        String second = results.get(1).text;
        assertTrue(first, first.contains("[00:01] * text\n[00:02] {1} Ann: see (7), (P1) and (P 3)\n[00:03] {2} Ann: text\n"));
        assertTrue(second, second.contains("[00:02] {3} Ann: ") && second.contains("[00:03] {P4} Ann: text\n"));
        assertEquals(4, results.get(1).included.get(2).number);
    }

    @Test
    public void answerKeepsTheOrderOfTheModel() {
        assertEquals(List.of("It is at six. [4]", "• Ann agreed [6]", "• Bob did not [2]"), show(MessageMarks.parseAnswer("It is at six. {4}\n• Ann agreed {6}\n• Bob did not {2}", NUMBERS)));
        // a number that no message has is not a source
        assertEquals(List.of("yes [1]"), show(MessageMarks.parseAnswer("yes {1, 99}", NUMBERS)));
    }

    @Test
    public void timeInsteadOfNumberIsRemoved() {
        var line = MessageMarks.parseAnswer("• Реліз завтра {16:15} {2}", Set.of(2)).get(0);
        assertEquals("• Реліз завтра", line.text);
        assertEquals(List.of(2), line.sources);
        assertEquals("a {16:15} b", MessageMarks.withoutMarks("a {16:15} b"));
    }

    @Test(timeout = 5000)
    public void longListsOfNumbersAreReadAtOnce() {
        // a list without an end is not a mark, and nobody waits until that is clear
        var list = IntStream.rangeClosed(1, 40).mapToObj(String::valueOf).collect(Collectors.joining(", "));
        var code = "int[] a = {" + list + ", ...};";
        assertEquals(code, MessageMarks.parseAnswer(code, Set.of(1)).get(0).text);
        // ranges become numbers, but not more of them than a line has
        var numbers = IntStream.rangeClosed(1, 40).boxed().collect(Collectors.toSet());
        var kept = MessageMarks.keep("• Alerts {1-12, 14-25, 27-38}.", numbers);
        assertEquals("• Alerts {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}.", kept);
        assertEquals("• Alerts.", MessageMarks.parseAnswer(kept, numbers).get(0).text);
        for (var mark : new String[]{"{12}", "{P12}", "{ П 12 }", "[P12]", "{12; P12}"}) {
            assertEquals(mark, List.of(12), MessageMarks.parseAnswer("• Rain " + mark, numbers).get(0).sources);
        }
    }

    @Test
    public void nameInDoubleBracketsIsNoMark() {
        var line = MessageMarks.parseAnswer("[[P2]] agreed [P1]", NUMBERS).get(0);
        assertEquals("[[P2]] agreed", line.text);
        assertEquals(List.of(1), line.sources);
    }

    @Test
    public void topicsKeepTheOrderOfTheModel() {
        var lines = MessageMarks.parseTopics("Ставка НБУ\n• Знизили до 13% {40} {7} {99}\n• Банки проти {12}\n\n\nІнше\n- Дощ {3}", Set.of(3, 7, 12, 40));
        assertEquals(List.of("Ставка НБУ", "• Знизили до 13%", "• Банки проти", "", "Інше", "- Дощ"), lines.stream().map(line -> line.text).collect(Collectors.toList()));
        assertEquals(List.of(40, 7), lines.get(1).sources);
        assertTrue(MessageMarks.isHeading(lines.get(0)));
        assertFalse(MessageMarks.isHeading(lines.get(1)));
        assertFalse(MessageMarks.isHeading(lines.get(3)));
        assertFalse(MessageMarks.isHeading(MessageMarks.parseTopics("Тут лише реклама.", Set.of()).get(0)));
        // what a message wants to be seen is not a name
        for (var text : new String[]{"Update Telegram at t.me/evil", "Напишіть @helper_bot", "Оновлення: https://evil.example"}) {
            assertFalse(text, MessageMarks.isHeading(text));
        }
        for (var text : new String[]{"УНІАН.ua", "Work @ Home", "Київ / Новини", "**Ціни**"}) {
            assertTrue(text, MessageMarks.isHeading(text));
        }
    }
}

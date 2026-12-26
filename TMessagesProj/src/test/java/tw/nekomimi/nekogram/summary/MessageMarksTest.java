package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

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
    public void pointsHaveTheirMessages() {
        var answer = parse("• Міст відкрито. {3}\n• Вода {1} {2}\n• Ярмарок {4, 5}.\n\n• Без джерела", Set.of());
        assertTrue(answer.top.isEmpty());
        assertEquals(List.of("• Міст відкрито. [3]", "• Вода [1, 2]", "• Ярмарок. [4, 5]", "", "• Без джерела"), show(answer.rest));
    }

    @Test
    public void unknownAndSpareNumbersAreDropped() {
        var answer = parse("• one {99}\n• two {1}{2}, {3}; {4}{5}\n• three {2} {2} {77}", Set.of());
        assertEquals(List.of("• one", "• two [1, 2, 3]", "• three [2]"), show(answer.rest));
    }

    @Test
    public void popularLinesGoFirst() {
        var answer = parse("• Перше {4}\n• Міст відкрито. {P2}\n• Нова станція {P1} {5}\n\n• Друге {6}", Set.of(1, 2));
        assertEquals(List.of("• Міст відкрито. [2]", "• Нова станція [1, 5]"), show(answer.top));
        assertEquals(List.of("• Перше [4]", "", "• Друге [6]"), show(answer.rest));
    }

    @Test
    public void popularMessageAmongOthersDoesNotTakeTheirPoint() {
        var answer = parse("• many {4} {5} {P1}\n• popular {P1}\n• again {P1}", Set.of(1));
        assertEquals(List.of("• popular [1]"), show(answer.top));
        assertEquals(List.of("• many [4, 5, 1]", "• again [1]"), show(answer.rest));
    }

    @Test
    public void marksOfSmallModels() {
        var answer = parse("Головне:\n- [P1]: one {P1}.\n* {п2} two {2}\nІнше\n• {P3, P4} both\n• {5}: three\n• four ({6})\n• five\n{7}\n• {P5}", Set.of(1, 2, 3, 4));
        assertEquals(List.of("• one. [1]", "• two [2]", "• both [3, 4]"), show(answer.top));
        // a mark alone belongs to the line above
        assertEquals(List.of("• three [5]", "• four [6]", "• five [7, 5]"), show(answer.rest));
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
        assertTrue(SummaryPrompt.system("Ukrainian", "", false, true, false, true, false, "").contains("(channel post)"));
        assertTrue(!SummaryPrompt.system("Ukrainian", "", false, true, true, false, true, "").contains("(channel post)"));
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
}

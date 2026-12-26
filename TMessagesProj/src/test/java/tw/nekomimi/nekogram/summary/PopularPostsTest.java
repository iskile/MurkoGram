package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import tw.nekomimi.nekogram.summary.SummaryPrompt.Entry;

public class PopularPostsTest {

    private static Entry post(int id, int views, int reactions, int forwards) {
        var entry = new Entry();
        entry.id = id;
        entry.body = "post " + id;
        entry.views = views;
        entry.reactions = reactions;
        entry.forwards = forwards;
        return entry;
    }

    /** Views fall towards the newest post, as in a real channel; everything else is in proportion to them. */
    private static ArrayList<Entry> channel(int count) {
        var posts = new ArrayList<Entry>();
        for (int i = 1; i <= count; i++) {
            int views = 100000 - i * 60000 / count;
            posts.add(post(i, views, views / 50 + i % 3, views / 400 + i % 2));
        }
        return posts;
    }

    private static List<Integer> marked(List<Entry> entries) {
        var ids = new ArrayList<Integer>();
        for (var entry : entries) {
            if (entry.label > 0) {
                ids.add(entry.id);
                assertEquals(ids.size(), entry.label);
            }
        }
        return ids;
    }

    @Test
    public void usualPostsAreNotMarked() {
        var posts = channel(30);
        assertEquals(0, PopularPosts.mark(posts, "channel"));
        assertEquals(List.of(), marked(posts));
    }

    @Test
    public void postsThatStandOutAreMarked() {
        var posts = channel(30);
        // the newest one has fewer reactions than any old one, but many for its views
        posts.get(29).views = 5000;
        posts.get(29).reactions = 700;
        posts.get(29).forwards = 60;
        posts.get(4).forwards *= 4;
        assertEquals(2, PopularPosts.mark(posts, "channel"));
        assertEquals(List.of(5, 30), marked(posts));
    }

    @Test
    public void oldPostsWithMoreViewsHaveNoAdvantage() {
        var posts = channel(30);
        posts.get(0).views *= 1.5;
        posts.get(0).reactions *= 1.5;
        posts.get(0).forwards *= 1.5;
        assertEquals(0, PopularPosts.mark(posts, "channel"));
    }

    @Test
    public void fewReactionsInSmallChannelAreNotPopularity() {
        var posts = new ArrayList<Entry>();
        for (int i = 1; i <= 10; i++) {
            posts.add(post(i, 40 + i, i % 3, 0));
        }
        posts.get(3).reactions = 5;
        posts.get(5).forwards = 1;
        assertEquals(0, PopularPosts.mark(posts, "channel"));
    }

    @Test
    public void numberOfMarksIsLimited() {
        var posts = channel(100);
        for (int i = 0; i < 100; i += 5) {
            posts.get(i).forwards *= 5 + i;
        }
        assertEquals(5, PopularPosts.mark(posts, "channel"));
        // the most popular ones, numbered from the oldest
        assertEquals(List.of(76, 81, 86, 91, 96), marked(posts));
        // again on fewer messages: the old marks are gone
        assertEquals(0, PopularPosts.mark(posts.subList(0, 4), "channel"));
        assertEquals(0, posts.get(0).label);
    }

    @Test
    public void groupsCountReactionsAndReplies() {
        var messages = new ArrayList<Entry>();
        for (int i = 1; i <= 40; i++) {
            messages.add(post(i, 0, i % 10 == 0 ? 1 : 0, 0));
        }
        assertEquals(0, PopularPosts.mark(messages, "group"));
        messages.get(9).reactions = 12;
        for (int i = 21; i < 30; i++) {
            messages.get(i).replyToId = 20;
        }
        assertEquals(2, PopularPosts.mark(messages, "group"));
        assertEquals(List.of(10, 20), marked(messages));
        assertEquals(0, PopularPosts.mark(messages, "private chat"));
        assertEquals(0, PopularPosts.mark(messages, "bot"));
        assertEquals(List.of(), marked(messages));
        assertEquals(0, PopularPosts.mark(messages.subList(0, 15), "group"));
    }

    @Test
    public void markedLinesGoFirst() {
        var answer = PopularPosts.arrange("• Перше\n• {P2} Міст відкрито.\n• {P1} Нова станція\n\n• Друге", Set.of(1, 2), "Головне", "Інше");
        assertEquals(2, answer.top.size());
        assertEquals("• Міст відкрито.", answer.top.get(0).text);
        assertEquals(2, answer.top.get(0).label);
        assertEquals("• Нова станція", answer.top.get(1).text);
        assertEquals("• Перше\n\n• Друге", answer.rest);
    }

    @Test
    public void marksOfSmallModels() {
        var answer = PopularPosts.arrange("Головне:\n- [P1]: one {P1}.\n* {п2} two\nІнше\n• {P3} {P4} both\n• {P1} again\n• {P9} unknown\n• {P5}", Set.of(1, 2, 3, 4, 5), "Головне", "Інше");
        assertEquals(3, answer.top.size());
        assertEquals("• one.", answer.top.get(0).text);
        assertEquals("• two", answer.top.get(1).text);
        // figures of one post would be wrong for a line about two
        assertEquals("• both", answer.top.get(2).text);
        assertEquals(0, answer.top.get(2).label);
        assertEquals(3, answer.top.get(2).firstLabel);
        assertEquals("• again\n• unknown", answer.rest);
    }

    @Test
    public void answerWithoutMarksStaysAsItIs() {
        var text = "Інше:\n• one [P1] (P2)\n\n• two";
        var answer = PopularPosts.arrange(text, Set.of(), "Головне", "Інше");
        assertTrue(answer.top.isEmpty());
        assertEquals(text, answer.rest);
        assertEquals("• one two", PopularPosts.plain("• {P1} one {P2} two"));
    }
}

package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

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
            if (entry.popular) {
                ids.add(entry.id);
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
        assertEquals(List.of(76, 81, 86, 91, 96), marked(posts));
        // again on fewer messages: the old marks are gone
        assertEquals(0, PopularPosts.mark(posts.subList(0, 4), "channel"));
        assertFalse(posts.get(0).popular);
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
}

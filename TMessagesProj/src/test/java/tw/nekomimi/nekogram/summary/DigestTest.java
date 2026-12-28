package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

public class DigestTest {

    @Test
    public void keepsEverything() {
        var digest = new Digest(3, 5_000_000_000L);
        digest.setName("Новини \"ранок\"");
        digest.on = true;
        digest.minutes = 7 * 60 + 5;
        digest.last = 1_700_000_000_123L;
        digest.chats.addAll(List.of(-1_001_234_567_890L, 77L));
        digest.folders.addAll(List.of(4, 2));
        digest.postTo = -1_009_999_999_999L;
        digest.postTopic = 12;
        digest.tags = "news ранок";
        digest.pictures = false;
        digest.posted = 345;
        digest.topics = false;
        digest.setQuery(" новини \"Києва\" ");
        digest.period = Period.ofLast(2 * Period.DAY);
        var other = new Digest(1, 6);

        var read = Digest.read(Digest.write(List.of(digest, other)));
        assertEquals(2, read.size());
        var copy = read.get(0);
        assertEquals(Digest.write(List.of(digest)), Digest.write(List.of(copy)));
        assertEquals("Новини \"ранок\"", copy.name);
        assertEquals(List.of(-1_001_234_567_890L, 77L), List.copyOf(copy.chats));
        assertEquals(List.of(4, 2), List.copyOf(copy.folders));
        assertEquals("#news #ранок", copy.getHashtags());
        assertTrue(copy.isPosted());
        assertFalse(copy.isAboutAll());
        assertFalse(copy.topics);
        assertEquals("новини \"Києва\"", copy.query);
        assertEquals(digest.period, copy.getPeriod());
        // from the chosen chats and not from all the channels
        assertFalse(copy.isSearch());

        assertEquals(Digest.DEFAULT_TIME, read.get(1).minutes);
        assertTrue(read.get(1).isAboutAll());
        assertTrue(read.get(1).pictures);
        assertFalse(read.get(1).on);
        assertEquals("", read.get(1).getHashtags());
        assertTrue(read.get(1).topics);
        assertFalse(read.get(1).isSearch());
        assertNull(read.get(1).getPeriod());
    }

    @Test
    public void searchHasAPeriod() {
        var digest = new Digest(4, 1);
        digest.setQuery("я".repeat(5000));
        assertEquals(AiPrompts.MAX_QUESTION_CHARS, digest.query.length());
        assertTrue(digest.isSearch());
        assertEquals(Period.ofLast(Period.DAY), digest.getPeriod());
        digest.period = Period.ofLast(Period.HOUR);
        assertEquals(Period.ofLast(Period.HOUR), digest.getPeriod());
        var once = new Digest(Digest.ONCE, 1);
        once.setQuery("Київ");
        assertNull(once.getPeriod());
    }

    @Test
    public void ids() {
        assertEquals(1, Digest.nextId(List.of()));
        assertEquals(8, Digest.nextId(List.of(new Digest(7, 1), new Digest(2, 1))));
    }

    @Test
    public void leavesOutBrokenOnes() {
        assertTrue(Digest.read("").isEmpty());
        assertTrue(Digest.read(null).isEmpty());
        assertTrue(Digest.read("{").isEmpty());
        var digests = Digest.read("[1, {\"id\": 0, \"user\": 5}, {\"id\": 2}, {\"id\": 4, \"user\": 5, \"minutes\": 99999, \"chats\": [0, 3]}]");
        assertEquals(1, digests.size());
        assertEquals(24 * 60 - 1, digests.get(0).minutes);
        assertEquals(Set.of(3L), digests.get(0).chats);
    }

    @Test
    public void takesTheFirstVersion() {
        assertNull(Digest.readFirst(false, "", 480, "", 0));
        assertNull(Digest.readFirst(false, "12", 480, "", 0));
        var digest = Digest.readFirst(true, "12", 540, "3,5", 99);
        assertEquals(12, digest.user);
        assertEquals(540, digest.minutes);
        assertEquals(99, digest.last);
        assertTrue(digest.on);
        assertEquals(List.of(3, 5), List.copyOf(digest.folders));
        // the folders are not lost when it is off
        assertFalse(Digest.readFirst(false, "12", 540, "3", 99).on);
    }

    @Test
    public void hashtags() {
        assertEquals("news morning", Digest.cleanTags("#news, morning"));
        assertEquals("новини_дня ранок", Digest.cleanTags("новини-дня #ранок #ранок"));
        assertEquals("a1", Digest.cleanTags("2024 a1 !!! _"));
        assertEquals("", Digest.cleanTags("  "));
        assertEquals("a b c d e", Digest.cleanTags("a b c d e f g"));
    }

    @Test
    public void cutsLongNames() {
        var digest = new Digest(1, 1);
        digest.setName("x".repeat(100));
        assertEquals(Digest.MAX_NAME, digest.name.length());
    }

    @Test
    public void remembersWhatHasBeenPosted() {
        var digest = new Digest(1, 1);
        digest.setDestination(-5, 3);
        digest.addReached(Map.of(Digest.getKey(-100, 0), 40, Digest.getKey(-100, 7), 50));
        digest.posting = true;
        digest = digest.copy();
        assertEquals(40, digest.getReached(-100, 0));
        assertEquals(50, digest.getReached(-100, 7));
        assertEquals(0, digest.getReached(-100, 8));
        assertTrue(digest.posting);

        // the sending has failed
        var before = digest.getReached();
        digest.addReached(Map.of(Digest.getKey(-100, 0), 60));
        assertEquals(60, digest.getReached(-100, 0));
        digest.setReached(before);
        assertEquals(40, digest.getReached(-100, 0));

        digest.setDestination(-6, 0);
        assertEquals(0, digest.getReached(-100, 7));
        assertFalse(digest.posting);
    }

    @Test
    public void forgetsTheOldestChats() {
        var digest = new Digest(1, 1);
        for (int i = 1; i <= 500; i++) {
            digest.addReached(Map.of(Digest.getKey(1, 0), i, Digest.getKey(1000 + i, 0), i));
        }
        assertEquals(500, digest.getReached(1, 0));
        assertEquals(500, digest.getReached(1500, 0));
        assertEquals(0, digest.getReached(1001, 0));
        assertEquals(400, digest.copy().getReached().size());
    }
}

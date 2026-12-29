package tw.nekomimi.nekogram.picker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class ChatRowsTest {

    private static ChatRow row(long id, String key, boolean unread) {
        return new ChatRow(id, key, key, "name" + id, false, unread, unread ? 3 : 0, false);
    }

    private static List<Long> ids(List<ChatRow> rows) {
        return rows.stream().map(ChatRow::id).toList();
    }

    private final List<ChatRow> rows = List.of(row(1, "ranni novini", true), row(2, "\"kiyiv\" 24", false), row(3, "robota", true), row(4, "novini kiyeva", false));

    @Test
    public void everyWordBeginsAWordOfTheTitle() {
        assertTrue(rows.get(0).matches("nov"));
        assertTrue(rows.get(0).matches(" nov ran "));
        assertTrue(rows.get(1).matches("kiyiv"));
        assertTrue(rows.get(1).matches("24"));
        assertFalse(rows.get(0).matches("ovini"));
        assertFalse(rows.get(0).matches("nov kiyiv"));
    }

    @Test
    public void usernameIsFoundWithItsSignAndWithout() {
        assertTrue(rows.get(2).matches("name3"));
        assertTrue(rows.get(2).matches("@name"));
        assertTrue(rows.get(2).matches("@"));
        // the sign is only for usernames
        assertFalse(rows.get(2).matches("@robota"));
        assertFalse(new ChatRow(5, "a", "a", "", false, false, 0, false).matches("b"));
    }

    @Test
    public void listedChatsKeepTheirPlaces() {
        var now = List.of(row(5, "new", true), row(3, "robota", false), row(1, "ranni novini", true));
        var merged = ChatRows.merge(rows, now);
        // 2 and 4 have gone, 5 has been loaded
        assertEquals(List.of(1L, 3L, 5L), ids(merged));
        // with what is known now
        assertFalse(merged.get(1).unread());
    }

    @Test
    public void mergeSkipsRepeatedChats() {
        assertEquals(List.of(1L), ids(ChatRows.merge(List.of(), List.of(row(1, "a", true), row(1, "a", true)))));
    }

    @Test
    public void onlyUnreadLeavesTheChosenOnes() {
        assertEquals(List.of(1L, 3L), ids(ChatRows.select(rows, Set.of(), row -> true, true, "")));
        assertEquals(List.of(4L, 1L, 3L), ids(ChatRows.select(rows, Set.of(4L), row -> true, true, "")));
        // but only in their folder
        assertEquals(List.of(1L), ids(ChatRows.select(rows, Set.of(4L), row -> row.id() < 3, true, "")));
    }

    @Test
    public void searchLooksEverywhere() {
        assertEquals(List.of(1L, 4L), ids(ChatRows.select(rows, Set.of(), row -> row.id() == 2, true, "novini")));
        assertEquals(List.of(), ids(ChatRows.select(rows, Set.of(1L), row -> true, false, "nothing")));
        // spaces are not a search
        assertEquals(List.of(2L), ids(ChatRows.select(rows, Set.of(), row -> row.id() == 2, false, "  ")));
    }

    @Test
    public void shownRowsDoNotMove() {
        // 1 has been read, 2 has something new, 3 has been left, 5 has been loaded
        var now = List.of(row(5, "new", true), row(1, "ranni novini", false), row(2, "\"kiyiv\" 24", true), row(4, "novini kiyeva", false));
        var shown = ChatRows.select(rows, Set.of(), row -> true, true, "");
        var merged = ChatRows.merge(rows, now);
        var kept = ChatRows.keep(shown, merged, ChatRows.select(merged, Set.of(5L), row -> true, true, ""));
        assertEquals(List.of(1L, 5L, 2L), ids(kept));
        assertFalse(kept.get(0).unread());
    }

    @Test
    public void toggleAllLeavesTheOtherChosenChats() {
        var chosen = new LinkedHashSet<>(List.of(9L, 3L));
        var some = new ArrayList<>(rows.subList(0, 3));
        assertFalse(ChatRows.areAllChosen(some, chosen));
        ChatRows.toggleAll(some, chosen);
        assertEquals(Set.of(9L, 1L, 2L, 3L), chosen);
        assertTrue(ChatRows.areAllChosen(some, chosen));
        ChatRows.toggleAll(some, chosen);
        assertEquals(Set.of(9L), chosen);
        assertFalse(ChatRows.areAllChosen(List.of(), chosen));
    }
}

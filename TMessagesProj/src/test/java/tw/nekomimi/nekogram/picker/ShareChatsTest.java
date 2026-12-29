package tw.nekomimi.nekogram.picker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

public class ShareChatsTest {

    private record Chat(long id, String folder) {
    }

    private static final Chat SAVED = new Chat(1, "");
    private static final Chat WORK = new Chat(2, "work");
    private static final Chat HOME = new Chat(3, "home");
    private static final Chat WORK_2 = new Chat(4, "work");
    private static final Chat FOUND = new Chat(5, "home");
    private static final Predicate<Chat> ALL = chat -> true;

    private final ShareChats<Chat> chats = new ShareChats<>(Chat::id);

    private static Predicate<Chat> in(String folder) {
        return chat -> chat.folder.equals(folder);
    }

    private static Predicate<Chat> chosen(Chat... chats) {
        return Set.of(chats)::contains;
    }

    @Test
    public void folderShowsItsChatsAndTheChosenOnes() {
        assertEquals(List.of(SAVED, WORK, HOME, WORK_2), chats.open(List.of(SAVED, WORK, HOME, WORK_2), ALL, chosen()));
        assertEquals(List.of(WORK, WORK_2), chats.open(List.of(SAVED, WORK, HOME, WORK_2), in("work"), chosen()));
        assertEquals(List.of(HOME, WORK, WORK_2), chats.open(List.of(WORK, WORK_2), in("work"), chosen(HOME, WORK_2)));
        assertEquals(List.of(SAVED, WORK, HOME, WORK_2), chats.open(List.of(HOME, WORK, WORK_2), ALL, chosen(HOME)));
        assertEquals(4, chats.size());
    }

    @Test
    public void loadedChatsComeAfterTheShownOnes() {
        chats.open(List.of(SAVED, HOME), ALL, chosen());
        // the order of the loaded ones is another one, because there are new messages
        assertEquals(List.of(SAVED, HOME, WORK), chats.add(List.of(SAVED, HOME), List.of(WORK, HOME, SAVED), ALL));
        // a chat of another folder is kept for it
        assertEquals(List.of(HOME), chats.open(List.of(SAVED, HOME, WORK), in("home"), chosen()));
        assertEquals(List.of(HOME), chats.add(List.of(HOME), List.of(WORK_2, WORK, HOME, SAVED), in("home")));
        assertEquals(List.of(WORK, WORK_2), chats.open(List.of(HOME), in("work"), chosen()));
    }

    @Test
    public void foundChatStaysAtTheBeginning() {
        chats.open(List.of(SAVED, WORK, HOME), ALL, chosen());
        var shown = List.of(SAVED, FOUND, WORK, HOME);
        assertEquals(List.of(SAVED, FOUND, WORK, HOME, WORK_2), chats.add(shown, List.of(SAVED, WORK_2, WORK, HOME), ALL));
        assertEquals(List.of(SAVED, FOUND, WORK, HOME, WORK_2), chats.open(shown, ALL, chosen()));
    }

    @Test
    public void folderOfAFoundChatIsKnownLater() {
        var stub = new Chat(5, "");
        chats.open(List.of(SAVED, WORK), ALL, chosen());
        assertEquals(List.of(), chats.open(List.of(SAVED, stub, WORK), in("home"), chosen()));
        // it comes to its folder when it is loaded, but the window goes on with the object that it has
        assertEquals(List.of(stub), chats.add(List.of(), List.of(SAVED, WORK, FOUND), in("home")));
        assertEquals(List.of(stub), chats.add(List.of(stub), List.of(SAVED, WORK, FOUND), in("home")));
    }

    @Test
    public void objectsAreNotReplaced() {
        // the window keeps the chosen topics by them
        var same = new Chat(2, "work");
        chats.open(List.of(SAVED, WORK), ALL, chosen());
        var now = chats.add(List.of(SAVED, WORK), List.of(same, HOME), ALL);
        assertSame(WORK, now.get(1));
        assertSame(WORK, chats.open(now, in("work"), chosen()).get(0));
    }

    @Test
    public void emptyWindowIsFilledLater() {
        assertEquals(List.of(), chats.open(List.of(), ALL, chosen()));
        assertEquals(List.of(SAVED, WORK), chats.add(List.of(), List.of(SAVED, WORK), ALL));
    }
}

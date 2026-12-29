package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Set;

public class WindowStateTest {

    private static WindowState of(WindowState.Phase phase) {
        var state = new WindowState();
        state.setPhase(phase, "text", null);
        return state;
    }

    @Test
    public void whatIsAtWorkIsKept() {
        assertTrue(of(WindowState.Phase.LOADING).isWorthKeeping(true));
        assertTrue(of(WindowState.Phase.MORE).isWorthKeeping(false));
        var asking = of(WindowState.Phase.RESULT);
        asking.setAsking(true);
        assertTrue(asking.isWorking());
        assertTrue(asking.isWorthKeeping(true));
    }

    @Test
    public void whatSaysNothingIsNotKept() {
        assertFalse(of(WindowState.Phase.EMPTY).isWorthKeeping(false));
        assertFalse(of(WindowState.Phase.MESSAGE).isWorthKeeping(false));
        assertFalse(of(WindowState.Phase.ERROR).isWorthKeeping(false));
        assertFalse(of(WindowState.Phase.RESULT).isWorthKeeping(true));
        assertTrue(of(WindowState.Phase.RESULT).isWorthKeeping(false));
    }

    @Test
    public void aTypedQuestionIsKept() {
        var state = of(WindowState.Phase.RESULT);
        state.leave("  \n", 0, false);
        assertFalse(state.isWorthKeeping(true));
        state.leave("who is", -5, false);
        assertTrue(state.isWorthKeeping(true));
        assertEquals("who is", state.getTyped());
        assertEquals(0, state.getScroll());
        state.leave(null, 12, false);
        assertEquals("", state.getTyped());
        assertEquals(12, state.getScroll());
    }

    @Test
    public void theNextPhaseForgetsTheError() {
        var state = new WindowState();
        Runnable retry = () -> {
        };
        state.setPhase(WindowState.Phase.ERROR, "no network", retry);
        assertEquals(retry, state.getRetry());
        state.setPhase(WindowState.Phase.RESULT, null, null);
        assertNull(state.getRetry());
        assertEquals("", state.getText());
    }

    @Test
    public void theTitleOfAProtectedChatIsGeneral() {
        assertEquals("AI summary · Friends", WindowState.getTitle("", "AI summary", " Friends\n", false));
        assertEquals("AI summary", WindowState.getTitle("", "AI summary", "Friends", true));
        assertEquals("AI summary", WindowState.getTitle("", "AI summary", " ", false));
        assertEquals("AI summary", WindowState.getTitle("", "AI summary", null, false));
    }

    @Test
    public void theOldestIdleWindowGoes() {
        var windows = List.of("new", "b", "c", "old");
        assertNull(WindowState.getSurplus(windows, 4, window -> false));
        assertEquals("old", WindowState.getSurplus(windows, 3, window -> false));
        assertEquals("b", WindowState.getSurplus(windows, 3, Set.of("c", "old")::contains));
        // the one that has just come stays, and nobody's work is lost
        assertNull(WindowState.getSurplus(windows, 3, Set.of("b", "c", "old")::contains));
    }

    @Test
    public void onlyMessagesHaveFailed() {
        var state = new WindowState();
        assertFalse(state.hasFailed());
        state.setPhase(WindowState.Phase.LOADING, "", null);
        assertFalse(state.hasFailed());
        state.setPhase(WindowState.Phase.ERROR, "no network", null);
        assertTrue(state.hasFailed());
        state.setPhase(WindowState.Phase.MESSAGE, "nothing", null);
        assertTrue(state.hasFailed());
        state.setPhase(WindowState.Phase.RESULT, null, null);
        assertFalse(state.hasFailed());
    }

    @Test
    public void markTellsWhatHasHappened() {
        assertEquals("Ready · Friends", WindowState.getTitle("Ready", "AI summary", "Friends", false));
        assertEquals("Ready · AI summary", WindowState.getTitle("Ready", "AI summary", "Friends", true));
        assertEquals("Failed · AI summary", WindowState.getTitle("Failed", "AI summary", "", false));
    }

    @Test
    public void onlyWorkThatEndsInTheBarIsMarked() {
        var state = new WindowState();
        state.setPhase(WindowState.Phase.RESULT, null, null);
        state.leave("", 0, false);
        assertFalse(state.updateMark());
        assertEquals(WindowState.Mark.NONE, state.getMark());

        state.setPhase(WindowState.Phase.LOADING, "", null);
        state.leave("", 0, true);
        assertTrue(state.isFull());
        assertFalse(state.updateMark());
        state.setPhase(WindowState.Phase.RESULT, null, null);
        assertTrue(state.updateMark());
        assertEquals(WindowState.Mark.READY, state.getMark());
        assertFalse(state.updateMark());

        // it goes on by itself, as with the questions that wait
        state.setAsking(true);
        assertTrue(state.updateMark());
        assertEquals(WindowState.Mark.NONE, state.getMark());
        state.setPhase(WindowState.Phase.ERROR, "", null);
        state.setAsking(false);
        assertTrue(state.updateMark());
        assertEquals(WindowState.Mark.FAILED, state.getMark());

        // the user has seen it
        state.leave("", 0, false);
        assertEquals(WindowState.Mark.NONE, state.getMark());
    }

    @Test
    public void failedQuestionIsMarkedThoughTheTextIsThere() {
        var state = new WindowState();
        state.setPhase(WindowState.Phase.RESULT, null, null);
        state.setAsking(true);
        state.leave("", 0, false);
        state.setFailed();
        state.setAsking(false);
        state.setPhase(WindowState.Phase.RESULT, null, null);
        assertTrue(state.updateMark());
        assertEquals(WindowState.Mark.FAILED, state.getMark());

        // the next try is a new one
        state.setAsking(true);
        state.leave("", 0, false);
        state.setAsking(false);
        assertTrue(state.updateMark());
        assertEquals(WindowState.Mark.READY, state.getMark());
    }
}

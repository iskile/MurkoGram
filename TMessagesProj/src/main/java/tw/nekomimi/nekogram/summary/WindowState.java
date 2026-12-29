package tw.nekomimi.nekogram.summary;

import java.util.List;
import java.util.function.Predicate;

/** What is in a window of the AI, also while no view shows it. The view gets it when it is made again. */
final class WindowState {

    enum Phase {
        EMPTY,
        // there is no text yet
        LOADING,
        // the owner makes the text from what it knows
        RESULT,
        // the text stays, and more of it is on its way
        MORE,
        // nothing to summarize
        MESSAGE,
        ERROR
    }

    private Phase phase = Phase.EMPTY;
    // of a loading, or the text of a message and of an error
    private CharSequence text = "";
    private Runnable retry;
    private CharSequence subtitle;
    private boolean asking;

    // a question that is not sent yet
    private String typed = "";
    // the offset of the line at the top
    private int scroll;
    // it takes the whole screen
    private boolean full;

    /** What has become of a window that was folded while it worked. */
    enum Mark {
        NONE,
        READY,
        FAILED
    }

    private Mark mark = Mark.NONE;
    private boolean awaited;
    // the last work has not come to anything, also when there is a text to show
    private boolean failed;

    Phase getPhase() {
        return phase;
    }

    void setPhase(Phase phase, CharSequence text, Runnable retry) {
        if (phase == Phase.LOADING || phase == Phase.MORE) {
            failed = false;
        }
        this.phase = phase;
        this.text = text == null ? "" : text;
        this.retry = retry;
    }

    CharSequence getText() {
        return text;
    }

    Runnable getRetry() {
        return retry;
    }

    /** @return null if it is still the one that the view begins with */
    CharSequence getSubtitle() {
        return subtitle;
    }

    void setSubtitle(CharSequence subtitle) {
        this.subtitle = subtitle;
    }

    boolean isAsking() {
        return asking;
    }

    void setAsking(boolean asking) {
        if (asking) {
            failed = false;
        }
        this.asking = asking;
    }

    String getTyped() {
        return typed;
    }

    int getScroll() {
        return scroll;
    }

    boolean isFull() {
        return full;
    }

    /** What the view does not tell anybody until it goes. */
    void leave(String typed, int scroll, boolean full) {
        this.typed = typed == null ? "" : typed;
        this.scroll = Math.max(0, scroll);
        this.full = full;
        mark = Mark.NONE;
        awaited = isWorking();
    }

    /** A question or a part of the work has failed, the rest is still shown. */
    void setFailed() {
        failed = true;
    }

    Mark getMark() {
        return mark;
    }

    /**
     * While the window is folded: something may have come.
     *
     * @return whether there is another mark now
     */
    boolean updateMark() {
        var old = mark;
        if (isWorking()) {
            awaited = true;
            mark = Mark.NONE;
        } else if (awaited) {
            awaited = false;
            mark = phase == Phase.ERROR || failed ? Mark.FAILED : Mark.READY;
        }
        return mark != old;
    }

    /** Somebody waits for it. */
    boolean isWorking() {
        return phase == Phase.LOADING || phase == Phase.MORE || asking;
    }

    /** It says only that something has failed, or that there is nothing. */
    boolean hasFailed() {
        return !isWorking() && (phase == Phase.ERROR || phase == Phase.MESSAGE);
    }

    /**
     * Whether a window that goes from the screen stays in the bar. One that says only that something has failed, or that
     * there is nothing, would be in the way there.
     *
     * @param empty the result is only a hint what can be asked
     */
    boolean isWorthKeeping(boolean empty) {
        return isWorking() || phase == Phase.RESULT && !(empty && typed.trim().isEmpty());
    }

    /**
     * The bar is on every screen, so it tells no more about a protected chat than what the window is for.
     *
     * @param mark what has happened to the window, instead of what it is for if it has a name; empty for nothing
     */
    static String getTitle(String mark, String heading, String name, boolean hidden) {
        String line = hidden || name == null ? "" : name.replaceAll("\\s+", " ").trim();
        if (line.isEmpty()) {
            return mark.isEmpty() ? heading : mark + " · " + heading;
        }
        return (mark.isEmpty() ? heading : mark) + " · " + line;
    }

    /**
     * The window that has to go when there are too many of them: the oldest one that nobody waits for.
     *
     * @param windows the newest is the first
     * @return null if there are not too many, or all of them are at work
     */
    static <T> T getSurplus(List<T> windows, int max, Predicate<T> working) {
        if (windows.size() <= max) {
            return null;
        }
        // the first one has just come
        for (int i = windows.size() - 1; i > 0; i--) {
            if (!working.test(windows.get(i))) {
                return windows.get(i);
            }
        }
        return null;
    }
}

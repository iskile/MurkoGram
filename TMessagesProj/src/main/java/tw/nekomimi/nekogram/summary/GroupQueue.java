package tw.nekomimi.nekogram.summary;

/**
 * Which group of messages is read next, see {@link GroupReader}: as many at once as the provider lets through, and
 * what has failed once more after the others. Plain Java, so it is unit-tested on the JVM (GroupQueueTest).
 */
final class GroupQueue {

    // a limit for a minute is over by then, a longer one is for the user to wait for
    static final int MAX_PAUSE = 65;
    /** Instead of a delay: there is no connection, the others would not get through either. */
    static final int OFFLINE = -2;
    private static final int MAX_PAUSES = 4;
    private static final int MAX_TRIES = 2;
    private static final int MAX_OFFLINE = 2;

    private enum State {
        WAITING,
        RUNNING,
        READ,
        GIVEN_UP
    }

    private final State[] states;
    private final int[] tries;
    private final int all;
    private int parallel;
    private int pause;
    private int pauses;
    // so many in a row
    private int offline;

    /** @param parallel that many are read at once */
    GroupQueue(int count, int parallel) {
        states = new State[count];
        tries = new int[count];
        all = parallel;
        this.parallel = parallel;
        for (int i = 0; i < count; i++) {
            states[i] = State.WAITING;
        }
    }

    /** @return the one to read now, -1 if there is none, or not now */
    int next() {
        if (pause > 0 || count(State.RUNNING) >= parallel) {
            return -1;
        }
        int next = -1;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == State.WAITING && (next < 0 || tries[i] < tries[next])) {
                next = i;
            }
        }
        // what has failed among others can go through alone
        if (next < 0 || tries[next] > 0 && count(State.RUNNING) > 0) {
            return -1;
        }
        states[next] = State.RUNNING;
        return next;
    }

    void read(int index) {
        states[index] = State.READ;
        offline = 0;
    }

    /** @param delay in seconds, 0 if it can be asked again at once, -1 if that is of no use, or {@link #OFFLINE} */
    void failed(int index, int delay) {
        tries[index]++;
        states[index] = State.WAITING;
        offline = delay == OFFLINE ? offline + 1 : 0;
        if (offline >= MAX_OFFLINE && getRead() == 0 && count(State.RUNNING) == 0) {
            giveUp();
        } else if (delay > MAX_PAUSE || delay > 0 && pause == 0 && pauses >= MAX_PAUSES) {
            // the others would get the same answer
            giveUp();
        } else if (delay > 0) {
            // they come too fast, that is not the fault of this one
            tries[index]--;
            parallel = 1;
            pauses += pause == 0 ? 1 : 0;
            pause = Math.max(pause, delay);
        } else if (delay == -1 || tries[index] >= MAX_TRIES) {
            states[index] = State.GIVEN_UP;
        }
    }

    private void giveUp() {
        for (int i = 0; i < states.length; i++) {
            if (states[i] == State.WAITING) {
                states[i] = State.GIVEN_UP;
            }
        }
        pause = 0;
    }

    /** The longest time in seconds that has been asked for, 0 if nothing has to wait. */
    int getPause() {
        return pause;
    }

    void endPause() {
        pause = 0;
    }

    /** What runs now is stopped and waits for the next time. */
    void stop() {
        for (int i = 0; i < states.length; i++) {
            if (states[i] == State.RUNNING) {
                states[i] = State.WAITING;
            }
        }
        pause = 0;
    }

    /** The user wants another try, what is read stays. */
    void again() {
        for (int i = 0; i < states.length; i++) {
            if (states[i] != State.READ) {
                states[i] = State.WAITING;
                tries[i] = 0;
            }
        }
        parallel = all;
        pauses = 0;
        pause = 0;
        offline = 0;
    }

    /** Nothing is left to do, maybe some are given up. */
    boolean isFinished() {
        return count(State.WAITING) + count(State.RUNNING) == 0;
    }

    int getRead() {
        return count(State.READ);
    }

    private int count(State state) {
        int count = 0;
        for (var one : states) {
            count += one == state ? 1 : 0;
        }
        return count;
    }
}

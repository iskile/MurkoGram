package tw.nekomimi.nekogram.summary;

import org.telegram.tgnet.TLRPC;

import java.util.List;
import java.util.Map;

/** Finds the messages that can answer a question, in rounds: if the answer is not there, the next one looks for something else. UI thread. */
interface MessageSearch {

    interface Listener {
        void onProgress(String status);

        /**
         * @param found there are none if nothing is found
         * @param ranks by the ids: the lower, the more the message has to do with the question; empty if all that is found fits
         */
        void onFound(TLRPC.messages_Messages found, Map<Integer, Integer> ranks);

        void onFailed(Throwable error, String message);
    }

    /** The next round, or the first one. */
    void find();

    boolean isBusy();

    boolean canGoOn();

    /** The model has got these messages, the next round is about others. */
    void setRead(List<SummaryPrompt.Entry> entries);

    /** The time that the question names does not count: the user has chosen another one for it. Before the first round. */
    void ignoreTime();

    /** The time that the answer is about, null if it is not limited. */
    SearchPlan.Time getTime();

    /** The time that the question itself names, for the next one that goes on with it; null if it names none. */
    SearchPlan.Time getToldTime();

    /** What has been looked for, empty if only the latest messages have been read. */
    String describe();

    void cancel();

    /**
     * How many there are.
     *
     * @param more Telegram has still others
     */
    record Count(int found, boolean more) {
    }

    /** What has been found in all the rounds, null if this is not known. */
    default Count getCount() {
        return null;
    }

    /** Telegram has stopped it before the end, see {@link PostSearch#isRefused}. */
    default boolean isCut() {
        return false;
    }

    /** Only {@link #describe} and the times are needed after the answer. */
    void release();
}

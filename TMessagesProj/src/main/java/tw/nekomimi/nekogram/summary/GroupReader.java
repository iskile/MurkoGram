package tw.nekomimi.nekogram.summary;

import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Reads the groups of {@link MessageGroups} at the same time, keeps the notes about them, and then asks for the one
 * answer. What is read stays for another try. UI thread.
 */
final class GroupReader {

    interface Listener {
        void onProgress();

        /** Every group is read, or as many of them as the model gives. */
        void onRead();

        /**
         * There is nothing to go on with.
         *
         * @param estimate of the tokens of the request that has failed
         */
        void onFailed(Throwable error, int estimate);
    }

    final List<SummaryPrompt.Result> groups;
    private final AiClient.Target target;
    private final List<String> systems;
    private final List<String> texts = new ArrayList<>();
    // how much of every text comes again with the next question, see AiProtocol.buildRequest
    private final int[] stable;
    private final String[] notes;
    private final GroupQueue queue;
    private final ArrayList<AiClient.Task> tasks = new ArrayList<>();
    private Runnable pause;
    // it can become later while it goes on
    private long pauseEnd;
    private boolean cut;
    // the one request for the answer
    private boolean finishing;
    // why there are no notes about a group
    private final Throwable[] errors;
    private Throwable lastError;

    /**
     * @param systems of every group
     * @param before  comes before the messages of each
     * @param after   comes after them
     * @param again   the next question can be about the same messages
     */
    GroupReader(AiClient.Target target, List<SummaryPrompt.Result> groups, List<String> systems, String before, String after, boolean again) {
        this.target = target;
        this.groups = groups;
        this.systems = systems;
        stable = new int[groups.size()];
        for (var group : groups) {
            stable[texts.size()] = again ? before.length() + group.text.length() : 0;
            texts.add(before + group.text + after);
            group.text = null;
        }
        notes = new String[groups.size()];
        errors = new Throwable[groups.size()];
        queue = new GroupQueue(groups.size(), AiClient.canReadAtOnce(target) ? Math.min(groups.size(), MessageGroups.MAX) : 1);
    }

    /** How many groups a question to this model may take. */
    static int getMax(AiClient.Target target) {
        return NekoConfig.aiSummaryGroups && !target.isDevice ? MessageGroups.MAX : 1;
    }

    void read(Listener listener) {
        finishing = false;
        goOn(listener);
    }

    private void goOn(Listener listener) {
        for (int i = queue.next(); i >= 0; i = queue.next()) {
            ask(i, listener);
        }
        if (queue.getPause() == 0) {
            // nobody waits for its end any more: the others are given up
            endPause();
        } else if (pause == null) {
            pause(() -> {
                queue.endPause();
                goOn(listener);
            }, listener::onProgress);
        }
        if (!queue.isFinished()) {
            listener.onProgress();
        } else if (queue.getRead() > 0) {
            listener.onRead();
        } else {
            listener.onFailed(lastError, 0);
        }
    }

    private void ask(int index, Listener listener) {
        var task = new AiClient.Task[1];
        task[0] = AiClient.complete(target, systems.get(index), texts.get(index), stable[index], (answer, error) -> {
            tasks.remove(task[0]);
            if (error == null && answer != null) {
                notes[index] = answer.getText();
                errors[index] = null;
                cut |= answer.getCut();
                queue.read(index);
            } else {
                lastError = errors[index] = error;
                if (error instanceof AiProtocol.TooLongException || error instanceof ChatGptClient.LimitException) {
                    // the others are the same
                    cancel();
                    listener.onFailed(error, SummaryPrompt.estimateTokens(systems.get(index)) + SummaryPrompt.estimateTokens(texts.get(index)));
                    return;
                }
                int delay = AiClient.getRetryDelay(error);
                queue.failed(index, delay);
                if (delay > 0) {
                    pauseEnd = Math.max(pauseEnd, SystemClock.elapsedRealtime() + delay * 1000L);
                }
            }
            goOn(listener);
        });
        tasks.add(task[0]);
    }

    /** Until {@link #pauseEnd}, with a word about it every second. */
    private void pause(Runnable next, Runnable onProgress) {
        pause = () -> {
            pause = null;
            if (SystemClock.elapsedRealtime() < pauseEnd) {
                pause(next, onProgress);
                onProgress.run();
            } else {
                pauseEnd = 0;
                next.run();
            }
        };
        AndroidUtilities.runOnUIThread(pause, Math.max(0, Math.min(1000, pauseEnd - SystemClock.elapsedRealtime())));
    }

    private void endPause() {
        if (pause != null) {
            AndroidUtilities.cancelRunOnUIThread(pause);
            pause = null;
        }
        pauseEnd = 0;
    }

    /** The answer from the notes. It is asked for once more if the provider was only busy: all the reading was for it. */
    void finish(String system, String user, Runnable onProgress, AiClient.Callback callback) {
        finishing = true;
        finish(system, user, true, onProgress, callback);
    }

    private void finish(String system, String user, boolean again, Runnable onProgress, AiClient.Callback callback) {
        onProgress.run();
        var task = new AiClient.Task[1];
        task[0] = AiClient.complete(target, system, user, (answer, error) -> {
            tasks.remove(task[0]);
            int delay = error == null ? -1 : AiClient.getRetryDelay(error);
            if (again && delay != -1 && delay <= GroupQueue.MAX_PAUSE) {
                pauseEnd = SystemClock.elapsedRealtime() + Math.max(0, delay) * 1000L;
                pause(() -> finish(system, user, false, onProgress, callback), onProgress);
                onProgress.run();
                return;
            }
            callback.onResult(answer, error);
        });
        tasks.add(task[0]);
    }

    /** What is being done now. */
    String getStatus() {
        long left = pause == null ? 0 : pauseEnd - SystemClock.elapsedRealtime();
        if (left > 0) {
            return LocaleController.formatString(R.string.AiGroupsWaiting, (int) Math.ceil(left / 1000d));
        }
        return finishing ? LocaleController.getString(R.string.AiGroupsJoining) : LocaleController.formatString(R.string.AiGroupsReading, queue.getRead(), groups.size());
    }

    void cancel() {
        for (var task : tasks) {
            task.cancel();
        }
        tasks.clear();
        endPause();
        queue.stop();
    }

    boolean isBusy() {
        return !tasks.isEmpty() || pause != null;
    }

    /** Every group is read or given up. */
    boolean isRead() {
        return queue.isFinished();
    }

    /** What is given up is read again. */
    void again() {
        lastError = null;
        Arrays.fill(errors, null);
        queue.again();
    }

    /** Why some of the messages are missing. */
    Throwable getError() {
        for (var error : errors) {
            if (error == lastError) {
                return error;
            }
        }
        // that one has been read since then
        for (var error : errors) {
            if (error != null) {
                return error;
            }
        }
        return lastError;
    }

    /** See {@link MessageGroups#getMissing}. */
    List<int[]> getMissing() {
        return MessageGroups.getMissing(groups, Arrays.asList(notes));
    }

    /** Some notes break off. */
    boolean isCut() {
        return cut;
    }

    /** Every message has been read. */
    boolean isWhole() {
        return queue.getRead() == groups.size();
    }

    /** Nothing has been found in any of them. */
    boolean isNothing() {
        for (var note : notes) {
            if (note != null && !AiPrompts.isNoAnswer(note)) {
                return false;
            }
        }
        return queue.getRead() > 0;
    }

    /** The groups that there are notes about. */
    List<SummaryPrompt.Result> getRead() {
        var read = new ArrayList<SummaryPrompt.Result>();
        for (int i = 0; i < notes.length; i++) {
            if (notes[i] != null) {
                read.add(groups.get(i));
            }
        }
        return read;
    }

    /** @param maxTokens 0 without a limit */
    String write(int maxTokens) {
        return MessageGroups.write(groups, Arrays.asList(notes), TimeZone.getDefault(), maxTokens);
    }

    /** An answer without the numbers that no note has given. */
    String check(String answer) {
        return MessageMarks.keep(answer, MessageGroups.getNumbers(groups, Arrays.asList(notes)));
    }

    /** The same for the same questions. */
    String getKey() {
        return String.join("\n", systems) + "\n" + String.join("\n", texts);
    }
}

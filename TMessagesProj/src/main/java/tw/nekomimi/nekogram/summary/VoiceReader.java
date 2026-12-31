package tw.nekomimi.nekogram.summary;

import android.text.TextUtils;
import android.util.LruCache;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.TranscribeButton;
import org.telegram.ui.Dictation.DictationAsr;
import org.telegram.ui.Dictation.DictationLanguages;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.function.IntConsumer;

import tw.nekomimi.nekogram.helpers.WhisperHelper;

/**
 * Turns voice and round video messages into text for a prompt. The text is made as after a tap on the button of the
 * message: with the service from the settings or with the recognition of Telegram, on the phone or on its server. The
 * free transcriptions of the week are left to the user. UI thread.
 */
public class VoiceReader {

    private static final int MAX_VOICES = 20;
    private static final int MAX_SECONDS = 15 * 60;
    private static final int MAX_TOTAL_SECONDS = 40 * 60;
    private static final int PARALLEL = 3;
    // a recording can take as long as it plays on a slow phone, and its model may have to be downloaded first
    private static final long TIMEOUT_MS = 90 * 1000L;

    /** @param local not from Telegram */
    private record Transcript(String text, boolean local) {
    }

    // messages that are not in the database have no other place for it
    private static final LruCache<String, Transcript> known = new LruCache<>(300);

    /** The message was loaded before its recording has been read here: the button in the chat does not have to do it again. */
    public static void fill(MessageObject message) {
        var transcript = known.get(getKey(message));
        var owner = message.messageOwner;
        if (transcript != null && !transcript.text.isEmpty() && TextUtils.isEmpty(owner.voiceTranscription)) {
            owner.voiceTranscription = transcript.text;
            owner.voiceTranscriptionWords = null;
            owner.voiceTranscriptionLocal = transcript.local;
            owner.voiceTranscriptionFinal = true;
        }
    }

    static class Voice {
        final MessageObject message;
        /** The chat is kept on the phone: the recording goes to nobody besides Telegram, which has it. */
        final boolean keep;
        /** Null until it is known, empty if nothing is said. */
        String text;
        // what the database has about the transcription
        private TLRPC.Message stored = new TLRPC.TL_message();

        Voice(MessageObject message, boolean keep) {
            this.message = message;
            this.keep = keep;
        }

        /** A recording that is played only once is not written down either. */
        static boolean canRead(MessageObject message) {
            return (message.isVoice() || message.isRoundVideo()) && message.messageOwner.media != null && message.messageOwner.media.ttl_seconds == 0;
        }
    }

    private enum Way {OWN, DEVICE, SERVER}

    interface Progress {
        void onProgress(int done, int total);
    }

    private final int account;
    private final List<Voice> voices;
    private final int portions;
    private final Progress progress;
    private final IntConsumer onDone;
    private final ArrayList<Attempt> running = new ArrayList<>();
    private final ArrayDeque<Voice> queue = new ArrayDeque<>();
    private int total;
    private int done;
    // recordings that stay without a text
    private int lost;
    private boolean finished;

    /** @param onDone gets the number of recordings without a text */
    /** @param portions of messages, each may have {@link #MAX_VOICES} */
    VoiceReader(int account, List<Voice> voices, int portions, Progress progress, IntConsumer onDone) {
        this.account = account;
        this.voices = voices;
        this.portions = portions;
        this.progress = progress;
        this.onDone = onDone;
    }

    private static String getKey(MessageObject message) {
        return UserConfig.getInstance(message.currentAccount).getClientUserId() + "|" + message.getDialogId() + "|" + message.getId();
    }

    void start() {
        var storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            for (var voice : voices) {
                voice.stored = storage.getMessageWithCustomParamsOnlyInternal(voice.message.getId(), voice.message.getDialogId());
            }
            AndroidUtilities.runOnUIThread(this::startUnknown);
        });
    }

    private void startUnknown() {
        if (finished) {
            return;
        }
        var unknown = new ArrayList<Voice>();
        for (var voice : voices) {
            var transcript = known.get(getKey(voice.message));
            if (transcript != null) {
                voice.text = transcript.text;
            } else if (voice.stored.voiceTranscriptionFinal) {
                // empty if nobody speaks there
                voice.text = voice.stored.voiceTranscription;
            }
            if (voice.text == null) {
                unknown.add(voice);
            }
        }
        // the newest ones first
        Collections.sort(unknown, (a, b) -> Integer.compare(b.message.messageOwner.date, a.message.messageOwner.date));
        double seconds = 0;
        for (var voice : unknown) {
            double duration = voice.message.getDuration();
            if (queue.size() < portions * MAX_VOICES && duration <= MAX_SECONDS && seconds + duration <= MAX_TOTAL_SECONDS && !getWays(voice).isEmpty()) {
                queue.add(voice);
                seconds += duration;
            } else {
                lost++;
            }
        }
        total = queue.size();
        next();
    }

    private void next() {
        for (var attempt : new ArrayList<>(running)) {
            if (attempt.isWaiting && !isDeviceBusy()) {
                // calls this again if it fails at once
                attempt.tryNext();
            }
        }
        while (!finished && !queue.isEmpty() && running.size() < PARALLEL) {
            var attempt = new Attempt(queue.peek());
            // one at a time on the phone
            if (attempt.isOnDevice() && !running.isEmpty()) {
                break;
            }
            queue.poll();
            running.add(attempt);
            attempt.tryNext();
        }
        if (finished) {
            return;
        }
        if (running.isEmpty() && queue.isEmpty()) {
            finished = true;
            onDone.accept(lost);
        } else {
            progress.onProgress(done, total);
        }
    }

    private boolean isDeviceBusy() {
        for (var attempt : running) {
            if (attempt.way == Way.DEVICE) {
                return true;
            }
        }
        return false;
    }

    void cancel() {
        finished = true;
        for (var attempt : new ArrayList<>(running)) {
            attempt.stop();
        }
        running.clear();
        queue.clear();
    }

    private static DictationAsr.Route getRoute(MessageObject message) {
        return DictationAsr.route(DictationLanguages.collectForFile(message.getDialogId()));
    }

    private ArrayDeque<Way> getWays(Voice voice) {
        var ways = new ArrayDeque<Way>();
        if (!voice.keep && WhisperHelper.useOwnService(voice.message) && WhisperHelper.isReady()) {
            ways.add(Way.OWN);
        }
        if (UserConfig.getInstance(account).isPremium() || TranscribeButton.isFreeTranscribeInChat(voice.message)) {
            ways.add(Way.SERVER);
        }
        if (DictationAsr.isLocalTranscriptionAvailable(account) && DictationAsr.fitsLocalTranscription(voice.message.getDuration())) {
            var route = getRoute(voice.message);
            if (route != null && !DictationAsr.needsManualDownload(route.model)) {
                if (DictationAsr.isLocalTranscription(account) && ways.peekLast() == Way.SERVER) {
                    ways.removeLast();
                    ways.add(Way.DEVICE);
                    ways.add(Way.SERVER);
                } else {
                    ways.add(Way.DEVICE);
                }
            }
        }
        return ways;
    }

    /** One recording, by all the ways in turn. */
    private class Attempt implements NotificationCenter.NotificationCenterDelegate {
        private final Voice voice;
        private final ArrayDeque<Way> ways;
        private final Runnable timeout = this::tryNext;
        private Way way;
        // for the model on the phone: it reads one recording at a time
        private boolean isWaiting;
        // callbacks of the previous way compare it and drop out
        private int number;
        private Runnable cancel;
        private String fileName;
        private long transcriptionId;
        private final HashMap<Long, String> updates = new HashMap<>();

        Attempt(Voice voice) {
            this.voice = voice;
            this.ways = getWays(voice);
        }

        boolean isOnDevice() {
            return ways.peek() == Way.DEVICE;
        }

        void stop() {
            number++;
            AndroidUtilities.cancelRunOnUIThread(timeout);
            var center = NotificationCenter.getInstance(account);
            center.removeObserver(this, NotificationCenter.fileLoaded);
            center.removeObserver(this, NotificationCenter.fileLoadFailed);
            center.removeObserver(this, NotificationCenter.voiceTranscriptionUpdate);
            if (cancel != null) {
                cancel.run();
                cancel = null;
            }
        }

        void tryNext() {
            stop();
            way = null;
            isWaiting = ways.peek() == Way.DEVICE && isDeviceBusy();
            if (isWaiting) {
                return;
            }
            way = ways.poll();
            if (way == null) {
                finish(null);
                return;
            }
            AndroidUtilities.runOnUIThread(timeout, TIMEOUT_MS + (long) (voice.message.getDuration() * 1000));
            if (way == Way.SERVER) {
                askServer();
            } else {
                loadFile();
            }
        }

        private void finish(String text) {
            stop();
            running.remove(this);
            done++;
            if (text == null) {
                lost++;
            } else {
                voice.text = text.trim();
                known.put(getKey(voice.message), new Transcript(voice.text, way != Way.SERVER));
                save();
            }
            next();
        }

        /** The text is there when the user opens it in the chat. */
        private void save() {
            var stored = voice.stored;
            stored.voiceTranscription = voice.text;
            stored.voiceTranscriptionFinal = true;
            stored.voiceTranscriptionLocal = way != Way.SERVER;
            stored.voiceTranscriptionId = way == Way.SERVER ? transcriptionId : 0;
            MessagesStorage.getInstance(account).updateMessageVoiceTranscription(voice.message.getDialogId(), voice.message.getId(), voice.text, stored);
        }

        private void loadFile() {
            var loader = FileLoader.getInstance(account);
            var file = loader.getPathToMessage(voice.message.messageOwner);
            if (file != null && file.exists()) {
                read(file);
                return;
            }
            var document = voice.message.getDocument();
            if (document == null) {
                tryNext();
                return;
            }
            fileName = FileLoader.getAttachFileName(document);
            var center = NotificationCenter.getInstance(account);
            center.addObserver(this, NotificationCenter.fileLoaded);
            center.addObserver(this, NotificationCenter.fileLoadFailed);
            loader.loadFile(document, voice.message, FileLoader.PRIORITY_HIGH, 0);
        }

        private void read(File file) {
            int current = number;
            if (way == Way.DEVICE) {
                var route = getRoute(voice.message);
                if (route == null) {
                    tryNext();
                    return;
                }
                cancel = DictationAsr.transcribeFile(file.getAbsolutePath(), route, (text, words, isFinal) -> {
                    if (current != number || !isFinal) {
                        return;
                    }
                    cancel = null;
                    if (text == null) {
                        tryNext();
                    } else {
                        finish(text);
                    }
                });
                return;
            }
            cancel = WhisperHelper.request(file.getAbsolutePath(), voice.message.isRoundVideo(), new WhisperHelper.WhisperCallback() {
                @Override
                public void onSuccess(@NonNull String text, @NonNull int[] words) {
                    if (current == number) {
                        finish(text);
                    }
                }

                @Override
                public void onError(@NonNull Throwable t) {
                    if (current == number) {
                        tryNext();
                    }
                }
            });
        }

        private void askServer() {
            transcriptionId = 0;
            updates.clear();
            // a long recording is answered with an update
            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.voiceTranscriptionUpdate);
            var request = new TLRPC.TL_messages_transcribeAudio();
            request.peer = MessagesController.getInstance(account).getInputPeer(voice.message.getDialogId());
            request.msg_id = voice.message.getId();
            int current = number;
            int token = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (current != number) {
                    return;
                }
                cancel = null;
                if (!(response instanceof TLRPC.TL_messages_transcribedAudio result)) {
                    tryNext();
                    return;
                }
                transcriptionId = result.transcription_id;
                if (!result.pending) {
                    finish(result.text == null ? "" : result.text);
                } else if (updates.containsKey(transcriptionId)) {
                    finish(updates.get(transcriptionId));
                }
            }), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
            cancel = () -> ConnectionsManager.getInstance(account).cancelRequest(token, true);
        }

        @Override
        public void didReceivedNotification(int id, int account, Object... args) {
            if (id == NotificationCenter.voiceTranscriptionUpdate) {
                // an update of the server about a message that is not shown
                if (args.length > 4 && args[1] instanceof Long update && args[2] instanceof String text && Boolean.TRUE.equals(args[4])) {
                    updates.put(update, text);
                    if (transcriptionId != 0 && transcriptionId == update) {
                        finish(text);
                    }
                }
                return;
            }
            if (!fileName.equals(args[0])) {
                return;
            }
            var center = NotificationCenter.getInstance(account);
            center.removeObserver(this, NotificationCenter.fileLoaded);
            center.removeObserver(this, NotificationCenter.fileLoadFailed);
            if (id == NotificationCenter.fileLoaded && args.length > 1 && args[1] instanceof File file) {
                read(file);
            } else {
                tryNext();
            }
        }
    }
}

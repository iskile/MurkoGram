package tw.nekomimi.nekogram.translator;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.TranslateController;
import org.telegram.tgnet.TLRPC;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.function.BooleanSupplier;

import tw.nekomimi.nekogram.summary.AiCoreClient;

/**
 * The messages of a chat that is translated as a whole, when a model does it. While the chat scrolls it asks for all
 * the messages near the screen again and again, and an answer takes seconds. Here each of them is asked for once, and
 * not at all if the user has turned the translation off meanwhile. UI thread.
 */
public final class AiTranslationQueue {

    private static final int PARALLEL = 4;

    private record Item(BooleanSupplier isNeeded, TLRPC.TL_textWithEntities query, TranslateController.PollText poll, String fl, String tl, Translator.TranslateCallBack callback) {
    }

    private final LinkedHashMap<String, Item> waiting = new LinkedHashMap<>();
    private final HashSet<String> running = new HashSet<>();
    // the filter of the model does not let them through
    private final HashSet<String> blocked = new HashSet<>();

    /**
     * @param key      the message and its version
     * @param isNeeded whether the chat is still translated to this language
     */
    public void translate(String key, BooleanSupplier isNeeded, TLRPC.TL_textWithEntities query, TranslateController.PollText poll, String fl, String tl, Translator.TranslateCallBack callback) {
        AndroidUtilities.runOnUIThread(() -> {
            // another model can manage what this one has not
            String full = AiTranslator.getTarget().setup + "|" + tl + "|" + key;
            if (running.contains(full) || blocked.contains(full)) {
                return;
            }
            // what is asked for last is on the screen now
            waiting.remove(full);
            waiting.put(full, new Item(isNeeded, query, poll, fl, tl, callback));
            next();
        });
    }

    private void next() {
        while (running.size() < PARALLEL && !waiting.isEmpty()) {
            String last = null;
            for (var key : waiting.keySet()) {
                last = key;
            }
            var key = last;
            var item = waiting.remove(key);
            if (!item.isNeeded.getAsBoolean()) {
                continue;
            }
            running.add(key);
            Translator.translate(item.query, item.poll, item.fl, item.tl, new Translator.TranslateCallBack() {
                @Override
                public void onSuccess(TLRPC.TL_textWithEntities translation, TranslateController.PollText poll, String sourceLanguage, String targetLanguage) {
                    running.remove(key);
                    item.callback.onSuccess(translation, poll, sourceLanguage, targetLanguage);
                    next();
                }

                @Override
                public void onError(Throwable t) {
                    running.remove(key);
                    if (t instanceof AiCoreClient.BlockedException) {
                        // only this message stays as it is
                        blocked.add(key);
                    } else if (item.isNeeded.getAsBoolean()) {
                        item.callback.onError(t);
                    }
                    next();
                }
            });
        }
    }
}

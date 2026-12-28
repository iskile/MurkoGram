package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import tw.nekomimi.nekogram.translator.Translator;

/**
 * Translates an article of the instant view in its place, a part after another, with the translator from the settings.
 * The page can be in the memory of its message too, so {@link #restore} has to be called when the article is closed.
 * UI thread.
 */
public final class ArticleTranslator {

    public interface Listener {
        /** Some more of the article is translated. */
        void onProgress(int done, int total);

        void onDone();

        /** What is translated stays. */
        void onFailed(Throwable error);
    }

    // a translator gets several paragraphs at once, so that it knows what they are about
    private static final int BATCH_CHARS = 3000;
    private static final int PARALLEL = 3;

    private final Listener listener;
    private final List<ArticleText> texts;
    private final ArrayDeque<List<ArticleText>> waiting = new ArrayDeque<>();
    // another try goes on with the others
    private final HashSet<ArticleText> translated = new HashSet<>();
    private int running;
    private Throwable failure;
    private int generation;

    public ArticleTranslator(TL_iv.Page page, Listener listener) {
        this.listener = listener;
        texts = ArticleText.of(page);
    }

    public boolean isEmpty() {
        return texts.isEmpty();
    }

    public void start() {
        generation++;
        running = 0;
        failure = null;
        waiting.clear();
        var batch = new ArrayList<ArticleText>();
        int chars = 0;
        for (var text : texts) {
            if (translated.contains(text)) {
                continue;
            }
            int length = text.getText().text.length();
            if (!batch.isEmpty() && chars + length > BATCH_CHARS) {
                waiting.add(batch);
                batch = new ArrayList<>();
                chars = 0;
            }
            batch.add(text);
            chars += length;
        }
        if (!batch.isEmpty()) {
            waiting.add(batch);
        }
        next();
    }

    private void next() {
        while (failure == null && running < PARALLEL && !waiting.isEmpty()) {
            translate(waiting.poll());
        }
        if (running == 0) {
            if (failure != null) {
                listener.onFailed(failure);
            } else if (waiting.isEmpty()) {
                listener.onDone();
            }
        }
    }

    private void translate(List<ArticleText> batch) {
        running++;
        int current = generation;
        // the translators find the language of the article themselves
        Translator.translate(ArticleText.join(batch), null, null, null, new Translator.TranslateCallBack() {
            @Override
            public void onSuccess(TLRPC.TL_textWithEntities translation, String sourceLanguage, String targetLanguage) {
                AndroidUtilities.runOnUIThread(() -> finish(current, batch, translation, null));
            }

            @Override
            public void onError(Throwable error) {
                AndroidUtilities.runOnUIThread(() -> finish(current, batch, null, error));
            }
        });
    }

    private void finish(int current, List<ArticleText> batch, TLRPC.TL_textWithEntities translation, Throwable error) {
        if (current != generation) {
            return;
        }
        running--;
        if (error != null) {
            FileLog.e(error);
            failure = error;
        } else if (translation == null || translation.text == null || !ArticleText.setAll(batch, translation)) {
            // the paragraphs are mixed up: fewer of them at once
            if (batch.size() > 1) {
                int half = batch.size() / 2;
                waiting.addFirst(new ArrayList<>(batch.subList(half, batch.size())));
                waiting.addFirst(new ArrayList<>(batch.subList(0, half)));
            }
        } else {
            translated.addAll(batch);
            listener.onProgress(translated.size(), texts.size());
        }
        next();
    }

    /** The original article is back, nothing is translated any more. */
    public void restore() {
        generation++;
        waiting.clear();
        translated.clear();
        for (var text : texts) {
            text.restore();
        }
    }
}

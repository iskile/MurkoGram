package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import tw.nekomimi.nekogram.translator.Translator;

/**
 * Translates an article of the instant view, a part after another, with the translator from the settings. The original
 * is in the memory of its message too, so it is a {@link #copy} that is translated. UI thread.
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
    private static final int MAX_UNMARKED = 3;

    private final Listener listener;
    private final List<ArticleText> texts;
    private final ArrayDeque<List<ArticleText>> waiting = new ArrayDeque<>();
    // another try goes on with the others
    private final HashSet<ArticleText> translated = new HashSet<>();
    private int running;
    private Throwable failure;
    // the translator has brought styles and links back at least once, and how many single texts have lost all of theirs
    private boolean keepsMarks;
    private int unmarked;
    private int generation;

    public ArticleTranslator(TL_iv.Page page, Listener listener) {
        this.listener = listener;
        texts = ArticleText.of(page);
    }

    /** The same page with texts of its own. */
    public static TLRPC.WebPage copy(TLRPC.WebPage page) {
        if (page.cached_page.web) {
            // made from a site here, no message has it
            return page;
        }
        try {
            var written = new SerializedData();
            Vector.serialize(written, page.cached_page.blocks);
            var read = new SerializedData(written.toByteArray());
            var content = new TL_iv.TL_page();
            content.blocks = Vector.deserialize(read, TL_iv.PageBlock::TLdeserialize, true);
            written.cleanup();
            read.cleanup();
            content.flags = page.cached_page.flags;
            content.part = page.cached_page.part;
            content.rtl = page.cached_page.rtl;
            content.url = page.cached_page.url;
            content.photos = page.cached_page.photos;
            content.documents = page.cached_page.documents;
            content.v2 = page.cached_page.v2;
            content.views = page.cached_page.views;
            content.local = page.cached_page.local;
            var copy = new TLRPC.TL_webPage();
            copy.flags = page.flags;
            copy.has_large_media = page.has_large_media;
            copy.video_cover_photo = page.video_cover_photo;
            copy.id = page.id;
            copy.url = page.url;
            copy.display_url = page.display_url;
            copy.hash = page.hash;
            copy.type = page.type;
            copy.site_name = page.site_name;
            copy.title = page.title;
            copy.description = page.description;
            copy.photo = page.photo;
            copy.embed_url = page.embed_url;
            copy.embed_type = page.embed_type;
            copy.embed_width = page.embed_width;
            copy.embed_height = page.embed_height;
            copy.duration = page.duration;
            copy.author = page.author;
            copy.document = page.document;
            copy.date = page.date;
            copy.attributes = page.attributes;
            copy.displayedText = page.displayedText;
            copy.archivePath = page.archivePath;
            copy.cached_page = content;
            return copy;
        } catch (Exception e) {
            // it is brought back when the article is closed
            FileLog.e(e);
            return page;
        }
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
        var source = ArticleText.join(batch);
        boolean marked = !source.entities.isEmpty();
        // the translators find the language of the article themselves
        Translator.translate(source, null, null, null, new Translator.TranslateCallBack() {
            @Override
            public void onSuccess(TLRPC.TL_textWithEntities translation, String sourceLanguage, String targetLanguage) {
                AndroidUtilities.runOnUIThread(() -> finish(current, batch, marked, translation, null));
            }

            @Override
            public void onError(Throwable error) {
                AndroidUtilities.runOnUIThread(() -> finish(current, batch, marked, null, error));
            }
        });
    }

    private void finish(int current, List<ArticleText> batch, boolean marked, TLRPC.TL_textWithEntities translation, Throwable error) {
        if (current != generation) {
            return;
        }
        running--;
        if (error != null) {
            FileLog.e(error);
            failure = error;
        } else if (translation == null || translation.text == null || hasLostMarks(batch, marked, translation) || !ArticleText.setAll(batch, translation)) {
            // the paragraphs are mixed up, or have no links any more: fewer of them at once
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

    /** One lost mark is enough for some translators to drop all the others. */
    private boolean hasLostMarks(List<ArticleText> batch, boolean marked, TLRPC.TL_textWithEntities translation) {
        if (!marked) {
            return false;
        }
        if (translation.entities.stream().anyMatch(ArticleText::isMark)) {
            keepsMarks = true;
            return false;
        }
        if (batch.size() == 1) {
            unmarked++;
            return false;
        }
        // there are translators that know no marks at all
        return keepsMarks || unmarked < MAX_UNMARKED;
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

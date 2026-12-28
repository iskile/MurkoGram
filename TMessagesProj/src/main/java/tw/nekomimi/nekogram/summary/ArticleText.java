package tw.nekomimi.nekogram.summary;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * One text of an article, a paragraph, a heading or a cell, on its way through a translator: its styles and links become
 * entities, and then styles and links again. What is no language (code, formulas, pictures) comes back as it was.
 * Uses nothing of Android, unit-tested on the JVM.
 */
final class ArticleText {

    private static final String LINK = "https://part.of.article/";
    private static final Pattern EMPTY_LINE = Pattern.compile("\\s*\\n[ \\t\\u00A0]*\\n\\s*");
    // stands for a picture in a line
    private static final String OBJECT = "▪";

    /** Some words with the styles around them, the outermost first. */
    private record Leaf(List<TL_iv.RichText> styles, TL_iv.RichText object, String text) {
    }

    private final TL_iv.RichText original;
    private final Consumer<TL_iv.RichText> setter;
    private final List<Leaf> leaves = new ArrayList<>();
    // anchors without a text, they do not go to the translator
    private final List<TL_iv.RichText> hidden = new ArrayList<>();

    private ArticleText(TL_iv.RichText original, Consumer<TL_iv.RichText> setter) {
        this.original = original;
        this.setter = setter;
        read(original, new ArrayList<>());
    }

    /** All the texts that can be translated, in the order of the article. */
    static List<ArticleText> of(TL_iv.Page page) {
        var texts = new ArrayList<ArticleText>();
        addBlocks(texts, page.blocks);
        return texts;
    }

    private static void add(List<ArticleText> texts, TL_iv.RichText text, Consumer<TL_iv.RichText> setter) {
        if (text == null) {
            return;
        }
        var one = new ArticleText(text, setter);
        for (var leaf : one.leaves) {
            if (leaf.object == null && leaf.text.chars().anyMatch(Character::isLetter)) {
                texts.add(one);
                return;
            }
        }
    }

    private static void addBlocks(List<ArticleText> texts, List<TL_iv.PageBlock> blocks) {
        if (blocks != null) {
            for (var block : blocks) {
                addBlock(texts, block);
            }
        }
    }

    private static void addCaption(List<ArticleText> texts, TL_iv.PageCaption caption) {
        if (caption != null) {
            add(texts, caption.text, text -> caption.text = text);
        }
    }

    private static void addBlock(List<ArticleText> texts, TL_iv.PageBlock block) {
        if (block == null || block instanceof TL_iv.pageBlockPreformatted || block instanceof TL_iv.pageBlockAuthorDate || block instanceof TL_iv.pageBlockMath || block instanceof TL_iv.pageBlockChannel) {
            return;
        }
        if (block instanceof TL_iv.pageBlockGroup group) {
            addBlocks(texts, group.blocks);
        } else if (block instanceof TL_iv.pageBlockCover cover) {
            addBlock(texts, cover.cover);
        } else if (block instanceof TL_iv.pageBlockDetails details) {
            add(texts, details.title, text -> details.title = text);
            addBlocks(texts, details.blocks);
        } else if (block instanceof TL_iv.pageBlockBlockquoteBlocks quote) {
            addBlocks(texts, quote.blocks);
            add(texts, quote.caption, text -> quote.caption = text);
        } else if (block instanceof TL_iv.pageBlockBlockquote quote) {
            add(texts, quote.text, text -> quote.text = text);
            add(texts, quote.caption, text -> quote.caption = text);
        } else if (block instanceof TL_iv.pageBlockPullquote quote) {
            add(texts, quote.text, text -> quote.text = text);
            add(texts, quote.caption, text -> quote.caption = text);
        } else if (block instanceof TL_iv.pageBlockList list) {
            for (var item : list.items) {
                if (item instanceof TL_iv.TL_pageListItemText line) {
                    add(texts, line.text, text -> line.text = text);
                } else if (item instanceof TL_iv.TL_pageListItemBlocks content) {
                    addBlocks(texts, content.blocks);
                }
            }
        } else if (block instanceof TL_iv.pageBlockOrderedList list) {
            for (var item : list.items) {
                if (item instanceof TL_iv.TL_pageListOrderedItemText line) {
                    add(texts, line.text, text -> line.text = text);
                } else if (item instanceof TL_iv.TL_pageListOrderedItemBlocks content) {
                    addBlocks(texts, content.blocks);
                }
            }
        } else if (block instanceof TL_iv.pageBlockTable table) {
            add(texts, table.title, text -> table.title = text);
            for (var row : table.rows) {
                for (var cell : row.cells) {
                    add(texts, cell.text, text -> cell.text = text);
                }
            }
        } else if (block instanceof TL_iv.pageBlockRelatedArticles related) {
            add(texts, related.title, text -> related.title = text);
        } else if (isHeading(block)) {
            // links inside of the article lead to the words of the heading
            var anchor = new TL_iv.textAnchor();
            anchor.name = RichMessageText.plain(block.text).toLowerCase().replaceAll("[\\[\\](){}]", "").replace(' ', '-');
            anchor.text = new TL_iv.textEmpty();
            int count = texts.size();
            add(texts, block.text, text -> block.text = text);
            if (texts.size() > count) {
                texts.get(count).hidden.add(anchor);
            }
        } else {
            if (block instanceof TL_iv.pageBlockEmbedPost post) {
                addBlocks(texts, post.blocks);
            } else if (block instanceof TL_iv.pageBlockCollage collage) {
                addBlocks(texts, collage.items);
            } else if (block instanceof TL_iv.pageBlockSlideshow slideshow) {
                addBlocks(texts, slideshow.items);
            } else {
                add(texts, block.text, text -> block.text = text);
            }
            addCaption(texts, block.caption);
        }
    }

    private static boolean isHeading(TL_iv.PageBlock block) {
        return block instanceof TL_iv.pageBlockTitle || block instanceof TL_iv.pageBlockHeader || block instanceof TL_iv.pageBlockHeading1 || block instanceof TL_iv.pageBlockHeading2
                || block instanceof TL_iv.pageBlockHeading3 || block instanceof TL_iv.pageBlockHeading4 || block instanceof TL_iv.pageBlockHeading5 || block instanceof TL_iv.pageBlockHeading6;
    }

    private void read(TL_iv.RichText text, List<TL_iv.RichText> styles) {
        if (text == null || text instanceof TL_iv.textEmpty) {
            return;
        }
        if (text instanceof TL_iv.textPlain plain) {
            if (plain.text != null && !plain.text.isEmpty()) {
                // an empty line stands between two texts
                leaves.add(new Leaf(new ArrayList<>(styles), null, plain.text.replaceAll("\\n\\s*\\n", "\n")));
            }
        } else if (text instanceof TL_iv.textConcat) {
            for (var part : text.texts) {
                read(part, styles);
            }
        } else if (copyStyle(text, null) == null) {
            String plain = RichMessageText.plain(text);
            leaves.add(new Leaf(new ArrayList<>(styles), text, plain.trim().isEmpty() ? OBJECT : plain));
        } else if (RichMessageText.plain(text).isEmpty() && !hasObject(text)) {
            hidden.add(text);
        } else {
            styles.add(text);
            read(text.text, styles);
            styles.remove(styles.size() - 1);
        }
    }

    private static boolean hasObject(TL_iv.RichText text) {
        if (text == null || text instanceof TL_iv.textEmpty || text instanceof TL_iv.textPlain) {
            return false;
        }
        if (text instanceof TL_iv.textConcat) {
            return text.texts.stream().anyMatch(ArticleText::hasObject);
        }
        return copyStyle(text, null) == null || hasObject(text.text);
    }

    /** @return null for what is no style of a text */
    private static TL_iv.RichText copyStyle(TL_iv.RichText style, TL_iv.RichText text) {
        TL_iv.RichText copy;
        if (style instanceof TL_iv.textBold) {
            copy = new TL_iv.textBold();
        } else if (style instanceof TL_iv.textItalic) {
            copy = new TL_iv.textItalic();
        } else if (style instanceof TL_iv.textUnderline) {
            copy = new TL_iv.textUnderline();
        } else if (style instanceof TL_iv.textStrike) {
            copy = new TL_iv.textStrike();
        } else if (style instanceof TL_iv.textSubscript) {
            copy = new TL_iv.textSubscript();
        } else if (style instanceof TL_iv.textSuperscript) {
            copy = new TL_iv.textSuperscript();
        } else if (style instanceof TL_iv.textMarked) {
            copy = new TL_iv.textMarked();
        } else if (style instanceof TL_iv.textSpoiler) {
            copy = new TL_iv.textSpoiler();
        } else if (style instanceof TL_iv.textUrl) {
            copy = new TL_iv.textUrl();
            copy.url = style.url;
            copy.webpage_id = style.webpage_id;
        } else if (style instanceof TL_iv.textEmail) {
            copy = new TL_iv.textEmail();
            copy.email = style.email;
        } else if (style instanceof TL_iv.textPhone phone) {
            var other = new TL_iv.textPhone();
            other.phone = phone.phone;
            copy = other;
        } else if (style instanceof TL_iv.textAnchor anchor) {
            var other = new TL_iv.textAnchor();
            other.name = anchor.name;
            copy = other;
        } else {
            return null;
        }
        copy.text = text;
        return copy;
    }

    /** The text for a translator. */
    TLRPC.TL_textWithEntities getText() {
        var result = new TLRPC.TL_textWithEntities();
        var text = new StringBuilder();
        for (int i = 0; i < leaves.size(); i++) {
            var leaf = leaves.get(i);
            if (leaf.object != null || !leaf.styles.isEmpty()) {
                var entity = new TLRPC.TL_messageEntityTextUrl();
                entity.offset = text.length();
                entity.length = leaf.text.length();
                entity.url = LINK + i;
                result.entities.add(entity);
            }
            text.append(leaf.text);
        }
        result.text = text.toString();
        return result;
    }

    /** Puts the translation of {@link #getText} into the article. */
    void setText(TLRPC.TL_textWithEntities translation) {
        var result = new TL_iv.textConcat();
        result.texts.addAll(hidden);
        var entities = new ArrayList<TLRPC.MessageEntity>();
        for (var entity : translation.entities) {
            if (getLeaf(entity) != null) {
                entities.add(entity);
            }
        }
        Collections.sort(entities, (a, b) -> Integer.compare(a.offset, b.offset));
        var used = new ArrayList<Leaf>();
        // of every part of the result
        var anchors = new ArrayList<TL_iv.textAnchor>(Collections.nCopies(result.texts.size(), null));
        int end = 0;
        for (var entity : entities) {
            var leaf = getLeaf(entity);
            int to = Math.min(entity.offset + entity.length, translation.text.length());
            if (entity.offset < end || to <= entity.offset || leaf.object != null && used.contains(leaf)) {
                continue;
            }
            if (entity.offset > end) {
                addPlain(result, translation.text.substring(end, entity.offset));
                anchors.add(null);
            }
            result.texts.add(style(leaf, translation.text.substring(entity.offset, to)));
            anchors.add(getAnchor(leaf));
            used.add(leaf);
            end = to;
        }
        addPlain(result, translation.text.substring(end));
        for (var leaf : leaves) {
            // a translator that loses the marks must not lose a picture; the words of the others are there
            if (leaf.object != null && !used.contains(leaf) && leaf.text.equals(OBJECT)) {
                result.texts.add(style(leaf, leaf.text));
                anchors.add(getAnchor(leaf));
            }
        }
        while (anchors.size() < result.texts.size()) {
            anchors.add(null);
        }
        joinAnchors(result.texts, anchors);
        setter.accept(result);
    }

    /** A footnote is found by its anchor: its parts, with what is between them, have to be in one and the same. */
    private static void joinAnchors(List<TL_iv.RichText> texts, List<TL_iv.textAnchor> anchors) {
        for (int i = 0; i < texts.size(); i++) {
            var anchor = anchors.get(i);
            if (anchor == null) {
                continue;
            }
            int last = i;
            for (int j = i + 1; j < texts.size() && (anchors.get(j) == null || anchors.get(j) == anchor); j++) {
                if (anchors.get(j) == anchor) {
                    last = j;
                }
            }
            var joined = new TL_iv.textAnchor();
            joined.name = anchor.name;
            if (last == i) {
                joined.text = texts.get(i);
            } else {
                joined.text = new TL_iv.textConcat();
                joined.text.texts.addAll(texts.subList(i, last + 1));
            }
            texts.subList(i + 1, last + 1).clear();
            anchors.subList(i + 1, last + 1).clear();
            texts.set(i, joined);
            for (int j = i + 1; j < texts.size(); j++) {
                if (anchors.get(j) == anchor) {
                    // the first one counts
                    anchors.set(j, null);
                }
            }
        }
    }

    private static TL_iv.textAnchor getAnchor(Leaf leaf) {
        for (var style : leaf.styles) {
            if (style instanceof TL_iv.textAnchor anchor) {
                return anchor;
            }
        }
        return null;
    }

    static boolean isMark(TLRPC.MessageEntity entity) {
        return entity.url != null && entity.url.startsWith(LINK);
    }

    private Leaf getLeaf(TLRPC.MessageEntity entity) {
        if (!isMark(entity)) {
            return null;
        }
        try {
            int index = Integer.parseInt(entity.url.substring(LINK.length()));
            return index >= 0 && index < leaves.size() ? leaves.get(index) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static TL_iv.RichText style(Leaf leaf, String text) {
        TL_iv.RichText result = leaf.object;
        if (result == null) {
            var plain = new TL_iv.textPlain();
            plain.text = text;
            result = plain;
        }
        var anchor = getAnchor(leaf);
        for (int i = leaf.styles.size() - 1; i >= 0; i--) {
            if (leaf.styles.get(i) != anchor) {
                result = copyStyle(leaf.styles.get(i), result);
            }
        }
        return result;
    }

    private static void addPlain(TL_iv.RichText result, String text) {
        if (!text.isEmpty()) {
            var plain = new TL_iv.textPlain();
            plain.text = text;
            result.texts.add(plain);
        }
    }

    void restore() {
        setter.accept(original);
    }

    /** Several texts together, with an empty line between them. */
    static TLRPC.TL_textWithEntities join(List<ArticleText> texts) {
        var result = new TLRPC.TL_textWithEntities();
        var text = new StringBuilder();
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) {
                text.append("\n\n");
            }
            var one = texts.get(i).getText();
            for (var entity : one.entities) {
                entity.offset += text.length();
                // the parts have the same numbers in every text
                entity.url = entity.url + "?" + i;
                result.entities.add(entity);
            }
            text.append(one.text.trim().isEmpty() ? OBJECT : one.text);
        }
        result.text = text.toString();
        return result;
    }

    /** Takes {@link #join} apart and puts the translations into the article, false if they are not the same number of texts. */
    static boolean setAll(List<ArticleText> texts, TLRPC.TL_textWithEntities translation) {
        var parts = new ArrayList<TLRPC.TL_textWithEntities>();
        if (texts.size() == 1) {
            parts.add(slice(translation, 0, translation.text.length(), 0));
        } else {
            var matcher = EMPTY_LINE.matcher(translation.text.stripTrailing());
            int start = 0;
            while (matcher.find()) {
                if (matcher.start() == 0) {
                    start = matcher.end();
                    continue;
                }
                parts.add(slice(translation, start, matcher.start(), parts.size()));
                start = matcher.end();
            }
            parts.add(slice(translation, start, translation.text.stripTrailing().length(), parts.size()));
        }
        if (parts.size() != texts.size()) {
            return false;
        }
        for (int i = 0; i < parts.size(); i++) {
            if (!parts.get(i).text.trim().isEmpty()) {
                texts.get(i).setText(parts.get(i));
            }
        }
        return true;
    }

    private static TLRPC.TL_textWithEntities slice(TLRPC.TL_textWithEntities source, int start, int end, int index) {
        var part = new TLRPC.TL_textWithEntities();
        part.text = source.text.substring(start, Math.max(start, end));
        for (var entity : source.entities) {
            String url = entity.url;
            if (url == null || !url.startsWith(LINK) || !url.endsWith("?" + index) || entity.offset < start || entity.offset + entity.length > end) {
                continue;
            }
            var copy = new TLRPC.TL_messageEntityTextUrl();
            copy.offset = entity.offset - start;
            copy.length = entity.length;
            copy.url = url.substring(0, url.lastIndexOf('?'));
            part.entities.add(copy);
        }
        return part;
    }
}

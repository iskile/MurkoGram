package tw.nekomimi.nekogram.summary;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.List;

/**
 * The text of a rich message: a post with headings, lists, tables and media between the paragraphs. Its content is
 * in blocks and the usual text field is empty. MessageObject.formatRichMessage makes a short preview for the list of
 * chats: it leaves out mentions, hashtags, captions, tables and the content of collapsed blocks.
 * Uses nothing of Android, unit-tested on the JVM.
 */
final class RichMessageText {

    /** A heading must not run into the next paragraph: the prompt has every message on one line. */
    static final String SEPARATOR = " | ";

    private final List<TLRPC.Document> documents;
    private final StringBuilder out = new StringBuilder();

    private RichMessageText(List<TLRPC.Document> documents) {
        this.documents = documents;
    }

    static String of(TL_iv.RichMessage message) {
        return of(message.blocks, message.documents, message.part);
    }

    /** An article of the instant view. */
    static String of(TL_iv.Page page) {
        return of(page.blocks, page.documents, page.part);
    }

    private static String of(List<TL_iv.PageBlock> blocks, List<TLRPC.Document> documents, boolean part) {
        var text = new RichMessageText(documents);
        text.blocks(blocks);
        if (part && text.out.length() > 0) {
            // the server sends only the beginning of a long one
            text.out.append(" …");
        }
        return text.out.toString();
    }

    private void add(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        if (out.length() > 0) {
            out.append(SEPARATOR);
        }
        out.append(text.trim());
    }

    private void media(String kind, TL_iv.PageCaption caption) {
        String text = caption == null ? "" : plain(caption.text).trim();
        add("[" + kind + "]" + (text.isEmpty() ? "" : " " + text));
    }

    private void blocks(List<TL_iv.PageBlock> blocks) {
        if (blocks != null) {
            for (var block : blocks) {
                block(block);
            }
        }
    }

    /** An item with blocks of its own: the mark belongs to the first of them. */
    private void item(String mark, TL_iv.RichText text, List<TL_iv.PageBlock> blocks) {
        if (blocks == null) {
            String plain = plain(text).trim();
            add(plain.isEmpty() ? "" : mark + plain);
            return;
        }
        int start = out.length();
        blocks(blocks);
        if (out.length() > start) {
            out.insert(start == 0 ? 0 : start + SEPARATOR.length(), mark);
        }
    }

    private static String checkbox(boolean checkbox, boolean checked) {
        return checkbox ? checked ? "[x] " : "[ ] " : "";
    }

    private void block(TL_iv.PageBlock block) {
        if (block == null || block instanceof TL_iv.pageBlockThinking) {
            return;
        }
        if (block instanceof TL_iv.pageBlockGroup group) {
            blocks(group.blocks);
        } else if (block instanceof TL_iv.pageBlockCover cover) {
            block(cover.cover);
        } else if (block instanceof TL_iv.pageBlockDetails details) {
            add(plain(details.title));
            blocks(details.blocks);
        } else if (block instanceof TL_iv.pageBlockBlockquoteBlocks quote) {
            blocks(quote.blocks);
            add(plain(quote.caption));
        } else if (block instanceof TL_iv.pageBlockBlockquote quote) {
            add(plain(quote.text));
            add(plain(quote.caption));
        } else if (block instanceof TL_iv.pageBlockPullquote quote) {
            add(plain(quote.text));
            add(plain(quote.caption));
        } else if (block instanceof TL_iv.pageBlockEmbedPost post) {
            add(post.author);
            blocks(post.blocks);
        } else if (block instanceof TL_iv.pageBlockCollage collage) {
            blocks(collage.items);
            caption(collage.caption);
        } else if (block instanceof TL_iv.pageBlockSlideshow slideshow) {
            blocks(slideshow.items);
            caption(slideshow.caption);
        } else if (block instanceof TL_iv.pageBlockList list) {
            for (var item : list.items) {
                if (item == null) {
                    continue;
                }
                String mark = "• " + checkbox(item.checkbox, item.checked);
                if (item instanceof TL_iv.TL_pageListItemText text) {
                    item(mark, text.text, null);
                } else if (item instanceof TL_iv.TL_pageListItemBlocks content) {
                    item(mark, null, content.blocks);
                }
            }
        } else if (block instanceof TL_iv.pageBlockOrderedList list) {
            int number = 0;
            for (var item : list.items) {
                number++;
                if (item == null) {
                    continue;
                }
                String mark = (item.num == null || item.num.isEmpty() ? String.valueOf(number) : item.num) + ". " + checkbox(item.checkbox, item.checked);
                if (item instanceof TL_iv.TL_pageListOrderedItemText text) {
                    item(mark, text.text, null);
                } else if (item instanceof TL_iv.TL_pageListOrderedItemBlocks content) {
                    item(mark, null, content.blocks);
                }
            }
        } else if (block instanceof TL_iv.pageBlockTable table) {
            add(plain(table.title));
            for (var row : table.rows) {
                var line = new StringBuilder();
                boolean first = true;
                boolean hasText = false;
                for (var cell : row.cells) {
                    String text = plain(cell.text).trim();
                    line.append(first ? "" : "; ").append(text);
                    first = false;
                    hasText |= !text.isEmpty();
                }
                add(hasText ? line.toString() : "");
            }
        } else if (block instanceof TL_iv.pageBlockRelatedArticles related) {
            add(plain(related.title));
            for (var article : related.articles) {
                add(article.title);
            }
        } else if (block instanceof TL_iv.pageBlockAuthorDate author) {
            add(plain(author.author));
        } else if (block instanceof TL_iv.pageBlockMath math) {
            add(math.source);
        } else if (block instanceof TL_iv.pageBlockChannel channel) {
            add(channel.channel == null ? null : channel.channel.title);
        } else if (block instanceof TL_iv.pageBlockPhoto) {
            media("photo", block.caption);
        } else if (block instanceof TL_iv.pageBlockVideo) {
            media("video", block.caption);
        } else if (block instanceof TL_iv.pageBlockAudio audio) {
            media(document("audio", audio.audio_id), block.caption);
        } else if (block instanceof TL_iv.pageBlockDocument document) {
            media(document("file", document.document_id), block.caption);
        } else if (block instanceof TL_iv.pageBlockMap) {
            media("map", block.caption);
        } else {
            // headings, paragraphs, code, footers
            add(plain(block.text));
            caption(block.caption);
        }
    }

    private void caption(TL_iv.PageCaption caption) {
        add(caption == null ? null : plain(caption.text));
    }

    private String document(String kind, long id) {
        for (var document : documents) {
            if (document == null || document.id != id) {
                continue;
            }
            String name = null;
            for (var attribute : document.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeAudio && attribute.title != null && !attribute.title.isEmpty()) {
                    boolean performer = attribute.performer != null && !attribute.performer.isEmpty();
                    return kind + ": " + (performer ? attribute.performer + " – " : "") + attribute.title;
                } else if (attribute instanceof TLRPC.TL_documentAttributeFilename) {
                    name = attribute.file_name;
                }
            }
            return name == null || name.isEmpty() ? kind : kind + ": " + name;
        }
        return kind;
    }

    static String plain(TL_iv.RichText text) {
        var builder = new StringBuilder();
        plain(text, builder);
        return builder.toString();
    }

    private static void plain(TL_iv.RichText text, StringBuilder builder) {
        if (text == null) {
            return;
        }
        String value = null;
        if (text instanceof TL_iv.textPlain plain) {
            value = plain.text;
        } else if (text instanceof TL_iv.textCustomEmoji emoji) {
            value = emoji.alt;
        } else if (text instanceof TL_iv.textMath math) {
            value = math.source;
        } else if (text instanceof TL_iv.textConcat) {
            for (var child : text.texts) {
                plain(child, builder);
            }
        } else if (text instanceof TL_iv.textDiff diff) {
            // its fields hide the ones of RichText
            plain(diff.text, builder);
        } else {
            // styles, links, mentions, hashtags, dates
            plain(text.text, builder);
        }
        if (value != null) {
            builder.append(value);
        }
    }
}

package tw.nekomimi.nekogram.summary;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;

/**
 * A digest as a post for a chat: the headings of the chats, their photos and points with links to the messages.
 * Telegram has posts with headings, lists and photos inside of them, but not everybody may write them. For the others
 * it becomes an album and usual messages. Only builds them, {@link DigestSender} sends them; unit-tested (DigestPostTest).
 */
final class DigestPost {

    /** In one album. */
    static final int MAX_ALBUM = 10;
    private static final int MAX_SECTION_PICTURES = 4;
    private static final int MAX_PICTURES = 30;

    /** A part of a line. */
    record Piece(String text, boolean bold, String url) {
    }

    record Line(List<Piece> pieces, boolean point) {
    }

    /** A usual message, or the caption of an album. */
    record Text(String text, ArrayList<TLRPC.MessageEntity> entities) {
    }

    private static class Section {
        final String heading;
        final ArrayList<Line> lines = new ArrayList<>();
        final ArrayList<TLRPC.Photo> pictures = new ArrayList<>();

        Section(String heading) {
            this.heading = heading;
        }
    }

    private final String title;
    private final String hashtags;
    private final ArrayList<Section> sections = new ArrayList<>();
    private final HashSet<Long> seen = new HashSet<>();
    /** The newest messages that it is about, see {@link Digest#addReached}. */
    final HashMap<String, Integer> reached = new HashMap<>();

    // the words come from other people, and the post from the user
    private final Predicate<String> knownLinks;

    /** @param knownLinks tells whether a link in the text comes from the messages */
    DigestPost(String title, String hashtags, Predicate<String> knownLinks) {
        // it can be what the user has asked
        this.title = AiLinks.disarm(title, url -> false);
        this.hashtags = hashtags;
        this.knownLinks = knownLinks;
    }

    /**
     * @param text     a line of the answer without the marks
     * @param links    to the messages it is about, these are shown after it; without an address if there cannot be a link
     * @param pictures of these messages
     */
    void add(String text, List<Piece> links, List<TLRPC.Photo> pictures) {
        boolean heading = links.isEmpty() && MessageMarks.isHeading(text.trim());
        text = AiLinks.disarm(text.trim(), knownLinks);
        if (text.isEmpty()) {
            return;
        }
        boolean point = text.startsWith("•") || text.startsWith("- ") || text.startsWith("* ") || text.startsWith("– ") || text.startsWith("— ");
        if (point) {
            text = text.substring(1).trim();
        } else if (heading) {
            var name = text.replace("**", "").replaceAll("^#+\\s*", "").replaceAll("\\s*:$", "").trim();
            if (!name.isEmpty()) {
                sections.add(new Section(name));
            }
            return;
        }
        if (sections.isEmpty()) {
            sections.add(new Section(""));
        }
        var section = sections.get(sections.size() - 1);
        var pieces = parse(text);
        var shown = new HashSet<Piece>();
        for (var link : links) {
            if (link.url != null && shown.add(link)) {
                pieces.add(new Piece(shown.size() == 1 ? "  " : ", ", false, null));
                pieces.add(link);
            }
        }
        section.lines.add(new Line(pieces, point));
        for (var picture : pictures) {
            if (section.pictures.size() < MAX_SECTION_PICTURES && seen.size() < MAX_PICTURES && seen.add(picture.id)) {
                section.pictures.add(picture);
            }
        }
    }

    /** "**bold**" is the only sign that the models use here. */
    private static ArrayList<Piece> parse(String text) {
        var pieces = new ArrayList<Piece>();
        var parts = text.split("\\*\\*", -1);
        for (int i = 0; i < parts.length; i++) {
            // the last sign without a pair is only left out
            if (!parts[i].isEmpty()) {
                pieces.add(new Piece(parts[i], i % 2 == 1 && i < parts.length - 1, null));
            }
        }
        return pieces;
    }

    // --- one rich message ---

    /** The photos of the blocks. */
    ArrayList<TLRPC.Photo> getPictures() {
        var pictures = new ArrayList<TLRPC.Photo>();
        for (var section : sections) {
            pictures.addAll(section.pictures);
        }
        return pictures;
    }

    ArrayList<TL_iv.PageBlock> getBlocks() {
        var blocks = new ArrayList<TL_iv.PageBlock>();
        var main = new TL_iv.pageBlockHeading2();
        main.text = plain(title);
        blocks.add(main);
        for (var section : sections) {
            if (!section.heading.isEmpty()) {
                var heading = new TL_iv.pageBlockHeading4();
                heading.text = plain(section.heading);
                blocks.add(heading);
            }
            if (section.pictures.size() == 1) {
                blocks.add(createPhoto(section.pictures.get(0)));
            } else if (section.pictures.size() > 1) {
                var collage = new TL_iv.pageBlockCollage();
                for (var picture : section.pictures) {
                    collage.items.add(createPhoto(picture));
                }
                collage.caption = createCaption();
                blocks.add(collage);
            }
            TL_iv.pageBlockList list = null;
            for (var line : section.lines) {
                if (!line.point) {
                    var paragraph = new TL_iv.pageBlockParagraph();
                    paragraph.text = rich(line.pieces);
                    blocks.add(paragraph);
                    list = null;
                    continue;
                }
                if (list == null) {
                    list = new TL_iv.pageBlockList();
                    blocks.add(list);
                }
                var item = new TL_iv.TL_pageListItemText();
                item.text = rich(line.pieces);
                list.items.add(item);
            }
        }
        if (!hashtags.isEmpty()) {
            var paragraph = new TL_iv.pageBlockParagraph();
            // the server finds the hashtags itself, as in the posts of the editor
            paragraph.text = plain(hashtags);
            blocks.add(paragraph);
        }
        return blocks;
    }

    private static TL_iv.pageBlockPhoto createPhoto(TLRPC.Photo photo) {
        var block = new TL_iv.pageBlockPhoto();
        block.photo_id = photo.id;
        block.caption = createCaption();
        return block;
    }

    private static TL_iv.PageCaption createCaption() {
        var caption = new TL_iv.PageCaption();
        caption.text = new TL_iv.textEmpty();
        caption.credit = new TL_iv.textEmpty();
        return caption;
    }

    private static TL_iv.RichText plain(String text) {
        var plain = new TL_iv.textPlain();
        plain.text = text;
        return plain;
    }

    private static TL_iv.RichText rich(List<Piece> pieces) {
        var concat = new TL_iv.textConcat();
        for (var piece : pieces) {
            var text = plain(piece.text);
            if (piece.bold) {
                var bold = new TL_iv.textBold();
                bold.text = text;
                text = bold;
            }
            if (piece.url != null) {
                var url = new TL_iv.textUrl();
                url.text = text;
                url.url = piece.url;
                text = url;
            }
            concat.texts.add(text);
        }
        return concat.texts.size() == 1 ? concat.texts.get(0) : concat;
    }

    // --- an album and usual messages ---

    /** A photo of every chat, then the second ones: an album has no room for all of them. */
    ArrayList<TLRPC.Photo> getAlbum() {
        var album = new ArrayList<TLRPC.Photo>();
        for (int i = 0; i < MAX_SECTION_PICTURES; i++) {
            for (var section : sections) {
                if (i < section.pictures.size() && album.size() < MAX_ALBUM) {
                    album.add(section.pictures.get(i));
                }
            }
        }
        return album;
    }

    /** The title alone, for an album when the text is too long for its caption. */
    Text getCaption() {
        return new Text(title, new ArrayList<>(Collections.singletonList(createEntity(new TLRPC.TL_messageEntityBold(), 0, title.length()))));
    }

    /** @param withTitle if it is not told already */
    ArrayList<Text> getTexts(int limit, boolean withTitle) {
        var lines = new ArrayList<List<Piece>>();
        var empty = Collections.<Piece>emptyList();
        if (withTitle) {
            lines.add(Collections.singletonList(new Piece(title, true, null)));
        }
        for (var section : sections) {
            lines.add(empty);
            if (!section.heading.isEmpty()) {
                lines.add(Collections.singletonList(new Piece(section.heading, true, null)));
            }
            for (var line : section.lines) {
                var pieces = new ArrayList<Piece>();
                if (line.point) {
                    pieces.add(new Piece("• ", false, null));
                }
                pieces.addAll(line.pieces);
                lines.add(pieces);
            }
        }
        if (!hashtags.isEmpty()) {
            lines.add(empty);
            lines.add(Collections.singletonList(new Piece(hashtags, false, null)));
        }
        var texts = new ArrayList<Text>();
        var text = new StringBuilder();
        var entities = new ArrayList<TLRPC.MessageEntity>();
        for (var line : lines) {
            int length = 0;
            for (var piece : line) {
                length += piece.text.length();
            }
            if (text.length() + 1 + length > limit && text.length() > 0) {
                texts.add(create(text, entities));
                text = new StringBuilder();
                entities = new ArrayList<>();
            }
            if (text.length() > 0) {
                text.append("\n");
            }
            for (var piece : line) {
                int start = text.length();
                // less only for one line longer than a whole message
                text.append(piece.text, 0, Math.min(piece.text.length(), Math.max(0, limit - start)));
                int end = text.length();
                if (end == start) {
                    break;
                }
                if (piece.bold) {
                    entities.add(createEntity(new TLRPC.TL_messageEntityBold(), start, end));
                }
                if (piece.url != null) {
                    var link = new TLRPC.TL_messageEntityTextUrl();
                    link.url = piece.url;
                    entities.add(createEntity(link, start, end));
                }
            }
        }
        if (text.toString().trim().length() > 0) {
            texts.add(create(text, entities));
        }
        return texts;
    }

    private static Text create(StringBuilder text, ArrayList<TLRPC.MessageEntity> entities) {
        // an empty line at the end is cut off by the server
        while (text.length() > 0 && text.charAt(text.length() - 1) == '\n') {
            text.setLength(text.length() - 1);
        }
        return new Text(text.toString(), entities);
    }

    private static TLRPC.MessageEntity createEntity(TLRPC.MessageEntity entity, int from, int to) {
        entity.offset = from;
        entity.length = to - from;
        return entity;
    }
}

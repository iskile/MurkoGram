package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public class DigestPostTest {

    private static DigestPost.Piece link(String time, String url) {
        return new DigestPost.Piece(time, false, url);
    }

    private static TLRPC.Photo photo(long id) {
        var photo = new TLRPC.TL_photo();
        photo.id = id;
        return photo;
    }

    private static List<TLRPC.Photo> photos(int from, int to) {
        var photos = new ArrayList<TLRPC.Photo>();
        for (int i = from; i <= to; i++) {
            photos.add(photo(i));
        }
        return photos;
    }

    private static DigestPost create() {
        var post = new DigestPost("News · 28 Dec", "#news", url -> true);
        post.add("**City:**", List.of(), List.of());
        post.add("• The **bridge** is open.", List.of(link("9:10", "https://t.me/city/5"), link("9:12", "https://t.me/city/6")), photos(1, 1));
        post.add("• No water", List.of(link("9:30", null)), photos(1, 3));
        post.add("", List.of(), List.of());
        post.add("## Work", List.of(), List.of());
        post.add("Quiet, one report.", List.of(), photos(10, 16));
        return post;
    }

    private static String show(TL_iv.RichText text) {
        if (text instanceof TL_iv.textConcat) {
            return text.texts.stream().map(DigestPostTest::show).collect(Collectors.joining());
        }
        if (text instanceof TL_iv.textBold) {
            return "<b>" + show(((TL_iv.textBold) text).text) + "</b>";
        }
        if (text instanceof TL_iv.textUrl) {
            return "<" + ((TL_iv.textUrl) text).url + " " + show(((TL_iv.textUrl) text).text) + ">";
        }
        return ((TL_iv.textPlain) text).text;
    }

    private static String show(TL_iv.PageBlock block) {
        if (block instanceof TL_iv.pageBlockHeading2) {
            return "# " + show(((TL_iv.pageBlockHeading2) block).text);
        }
        if (block instanceof TL_iv.pageBlockHeading4) {
            return "## " + show(((TL_iv.pageBlockHeading4) block).text);
        }
        if (block instanceof TL_iv.pageBlockPhoto) {
            return "photo " + ((TL_iv.pageBlockPhoto) block).photo_id;
        }
        if (block instanceof TL_iv.pageBlockCollage) {
            return ((TL_iv.pageBlockCollage) block).items.stream().map(DigestPostTest::show).collect(Collectors.joining(", ", "[", "]"));
        }
        if (block instanceof TL_iv.pageBlockList) {
            return ((TL_iv.pageBlockList) block).items.stream().map(item -> "- " + show(((TL_iv.TL_pageListItemText) item).text)).collect(Collectors.joining("\n"));
        }
        return show(((TL_iv.pageBlockParagraph) block).text);
    }

    @Test
    public void richPost() {
        var post = create();
        assertFalse(post.isEmpty());
        assertEquals("# News · 28 Dec\n"
                + "## City\n"
                + "[photo 1, photo 2, photo 3]\n"
                + "- The <b>bridge</b> is open.  <https://t.me/city/5 9:10>, <https://t.me/city/6 9:12>\n"
                + "- No water  9:30\n"
                + "## Work\n"
                + "[photo 10, photo 11, photo 12, photo 13]\n"
                + "Quiet, one report.\n"
                + "#news", post.getBlocks().stream().map(DigestPostTest::show).collect(Collectors.joining("\n")));
        assertEquals(List.of(1L, 2L, 3L, 10L, 11L, 12L, 13L), post.getPictures().stream().map(photo -> photo.id).collect(Collectors.toList()));
        // a photo of every chat goes first
        assertEquals(List.of(1L, 10L, 2L, 11L, 3L, 12L, 13L), post.getAlbum().stream().map(photo -> photo.id).collect(Collectors.toList()));
    }

    @Test
    public void usualMessage() {
        var texts = create().getTexts(4096, true);
        assertEquals(1, texts.size());
        var text = texts.get(0).text();
        assertEquals("News · 28 Dec\n\nCity\n• The bridge is open.  9:10, 9:12\n• No water  9:30\n\nWork\nQuiet, one report.\n\n#news", text);
        var marked = texts.get(0).entities().stream().map(entity -> entity.getClass().getSimpleName() + " " + text.substring(entity.offset, entity.offset + entity.length) + (entity.url == null ? "" : " " + entity.url)).collect(Collectors.toList());
        assertEquals(List.of("TL_messageEntityBold News · 28 Dec", "TL_messageEntityBold City", "TL_messageEntityBold bridge",
                "TL_messageEntityTextUrl 9:10 https://t.me/city/5", "TL_messageEntityTextUrl 9:12 https://t.me/city/6", "TL_messageEntityBold Work"), marked);
    }

    @Test
    public void splitsBetweenLines() {
        var post = new DigestPost("T", "#t", url -> true);
        for (int i = 0; i < 40; i++) {
            post.add("• point " + i + " " + "x".repeat(50), List.of(link("1:0" + i % 10, "u" + i)), List.of());
        }
        var texts = post.getTexts(500, true);
        assertTrue(texts.size() > 4);
        int points = 0;
        for (var text : texts) {
            assertTrue(text.text().length() <= 500);
            assertEquals(text.text().trim(), text.text());
            for (var line : text.text().split("\n")) {
                points += line.startsWith("• point") && line.contains("  1:0") ? 1 : 0;
            }
            for (var entity : text.entities()) {
                assertTrue(entity.offset + entity.length <= text.text().length());
            }
        }
        assertEquals(40, points);
        assertTrue(texts.get(texts.size() - 1).text().endsWith("#t"));
    }

    @Test
    public void oneEndlessLine() {
        var post = new DigestPost("T", "", url -> true);
        post.add("• " + "x".repeat(900), List.of(link("1:00", "u")), List.of());
        for (var text : post.getTexts(300, false)) {
            assertTrue(text.text().length() <= 300);
        }
    }

    @Test
    public void nothingToTell() {
        assertTrue(new DigestPost("T", "", url -> true).isEmpty());
        var post = new DigestPost("T", "", url -> true);
        post.add("City", List.of(), List.of());
        assertTrue(post.isEmpty());
        // points without a heading
        post = new DigestPost("T", "", url -> true);
        post.add("- one", List.of(), List.of());
        assertFalse(post.isEmpty());
        assertEquals("T\n\n• one", post.getTexts(100, true).get(0).text());
    }
}

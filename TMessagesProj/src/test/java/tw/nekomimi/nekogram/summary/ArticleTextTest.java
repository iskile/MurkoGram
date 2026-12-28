package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.List;

public class ArticleTextTest {

    private static TL_iv.RichText plain(String text) {
        var plain = new TL_iv.textPlain();
        plain.text = text;
        return plain;
    }

    private static TL_iv.RichText concat(TL_iv.RichText... parts) {
        var concat = new TL_iv.textConcat();
        concat.texts.addAll(List.of(parts));
        return concat;
    }

    private static TL_iv.RichText bold(TL_iv.RichText text) {
        var bold = new TL_iv.textBold();
        bold.text = text;
        return bold;
    }

    private static TL_iv.RichText link(String url, TL_iv.RichText text) {
        var link = new TL_iv.textUrl();
        link.url = url;
        link.webpage_id = 7;
        link.text = text;
        return link;
    }

    private static TL_iv.PageBlock paragraph(TL_iv.RichText text) {
        var paragraph = new TL_iv.pageBlockParagraph();
        paragraph.text = text;
        return paragraph;
    }

    private static TL_iv.Page page(TL_iv.PageBlock... blocks) {
        var page = new TL_iv.TL_page();
        page.blocks.addAll(List.of(blocks));
        return page;
    }

    /** As a translator does: other words, the marks around the same ones. */
    private static TLRPC.TL_textWithEntities translate(TLRPC.TL_textWithEntities source, String... words) {
        var result = new TLRPC.TL_textWithEntities();
        result.text = source.text;
        result.entities.addAll(source.entities);
        for (int i = 0; i < words.length; i += 2) {
            int at = result.text.indexOf(words[i]);
            assertTrue(words[i], at >= 0);
            int more = words[i + 1].length() - words[i].length();
            result.text = result.text.substring(0, at) + words[i + 1] + result.text.substring(at + words[i].length());
            for (var entity : result.entities) {
                if (entity.offset > at) {
                    entity.offset += more;
                } else if (entity.offset + entity.length >= at + words[i].length()) {
                    entity.length += more;
                }
            }
        }
        return result;
    }

    @Test
    public void stylesAndLinksComeBack() {
        var original = concat(plain("The "), bold(link("https://a.b/c", plain("bridge"))), plain(" is open."));
        var block = paragraph(original);
        var texts = ArticleText.of(page(block));
        assertEquals(1, texts.size());
        var source = ArticleText.join(texts);
        assertEquals("The bridge is open.", source.text);
        assertEquals(1, source.entities.size());
        assertTrue(ArticleText.setAll(texts, translate(source, "The ", "Цей ", "bridge", "міст", "is open", "відкрито")));
        assertEquals("Цей міст відкрито.", RichMessageText.plain(block.text));
        var bold = block.text.texts.get(1);
        assertTrue(bold instanceof TL_iv.textBold);
        assertTrue(bold.text instanceof TL_iv.textUrl);
        assertEquals("https://a.b/c", bold.text.url);
        assertEquals(7, bold.text.webpage_id);
        assertEquals("міст", RichMessageText.plain(bold));

        texts.get(0).restore();
        assertSame(original, block.text);
        assertEquals("The bridge is open.", RichMessageText.plain(original));
    }

    @Test
    public void codePicturesAndAnchorsStay() {
        var code = new TL_iv.textFixed();
        code.text = plain("git push");
        var picture = new TL_iv.textImage();
        picture.document_id = 5;
        var anchor = new TL_iv.textAnchor();
        anchor.name = "top";
        anchor.text = new TL_iv.textEmpty();
        var block = paragraph(concat(anchor, plain("Run "), code, plain(" now "), picture));
        var texts = ArticleText.of(page(block));
        var source = ArticleText.join(texts);
        assertEquals("Run git push now ▪", source.text);
        // even if the translator changes the code and loses the picture
        var translation = translate(source, "Run ", "Виконай ", "git push", "гіт пуш", " now ", " зараз ");
        translation.entities.remove(1);
        translation.text = translation.text.replace("▪", "");
        assertTrue(ArticleText.setAll(texts, translation));
        assertEquals("Виконай git push зараз ", RichMessageText.plain(block.text));
        assertSame(anchor, block.text.texts.get(0));
        assertTrue(block.text.texts.contains(code));
        assertSame(picture, block.text.texts.get(block.text.texts.size() - 1));
    }

    @Test
    public void partsOfFootnoteHaveOneAnchor() {
        var italic = new TL_iv.textItalic();
        italic.text = plain("Nature");
        var anchor = new TL_iv.textAnchor();
        anchor.name = "note1";
        anchor.text = concat(plain("Smith, "), italic, plain(", 2019"));
        var block = paragraph(concat(plain("See "), anchor, plain(" and others.")));
        var texts = ArticleText.of(page(block));
        assertTrue(ArticleText.setAll(texts, translate(ArticleText.join(texts), "See ", "Див. ", "Smith", "Сміт", " and others", " та інші")));
        assertEquals("Див. Сміт, Nature, 2019 та інші.", RichMessageText.plain(block.text));
        var anchors = block.text.texts.stream().filter(text -> text instanceof TL_iv.textAnchor).toList();
        assertEquals(1, anchors.size());
        assertEquals("note1", ((TL_iv.textAnchor) anchors.get(0)).name);
        assertEquals("Сміт, Nature, 2019", RichMessageText.plain(anchors.get(0)));
        assertTrue(anchors.get(0).text.texts.get(1) instanceof TL_iv.textItalic);
    }

    @Test
    public void linksToHeadingsStillWork() {
        var heading = new TL_iv.pageBlockHeader();
        heading.text = plain("How to install (short)");
        var texts = ArticleText.of(page(heading));
        assertTrue(ArticleText.setAll(texts, translate(ArticleText.join(texts), "How to install (short)", "Як установити")));
        assertEquals("Як установити", RichMessageText.plain(heading.text));
        assertEquals("how-to-install-short", ((TL_iv.textAnchor) heading.text.texts.get(0)).name);
    }

    @Test
    public void severalTextsAreTranslatedTogether() {
        var first = paragraph(concat(plain("One "), bold(plain("two"))));
        var item = new TL_iv.TL_pageListItemText();
        item.text = concat(bold(plain("three")), plain("\n\nfour"));
        var list = new TL_iv.pageBlockList();
        list.items.add(item);
        var code = new TL_iv.pageBlockPreformatted();
        code.text = plain("code");
        var texts = ArticleText.of(page(first, code, list, paragraph(plain("12 — 15"))));
        // neither the code nor the numbers
        assertEquals(2, texts.size());
        var source = ArticleText.join(texts);
        assertEquals("One two\n\nthree\nfour", source.text);
        // some translators leave one line break more, or a blank in the empty line
        assertTrue(ArticleText.setAll(texts, translate(source, "\n\n", " \n \n\n", "One", "Один", "two", "два", "three", "три", "four", "чотири")));
        assertEquals("Один два", RichMessageText.plain(first.text));
        assertEquals("три\nчотири", RichMessageText.plain(item.text));
        assertTrue(item.text.texts.get(0) instanceof TL_iv.textBold);
        assertEquals("code", RichMessageText.plain(code.text));

        var mixed = ArticleText.join(texts);
        mixed.text = "Один два три чотири";
        assertFalse(ArticleText.setAll(texts, mixed));
        assertEquals("Один два", RichMessageText.plain(first.text));
    }
}

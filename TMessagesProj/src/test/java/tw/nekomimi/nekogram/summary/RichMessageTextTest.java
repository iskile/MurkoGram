package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.Arrays;

public class RichMessageTextTest {

    private static TL_iv.RichText plain(String value) {
        var text = new TL_iv.textPlain();
        text.text = value;
        return text;
    }

    private static <T extends TL_iv.RichText> T style(T style, String value) {
        style.text = plain(value);
        return style;
    }

    private static TL_iv.RichText concat(TL_iv.RichText... texts) {
        var concat = new TL_iv.textConcat();
        concat.texts.addAll(Arrays.asList(texts));
        return concat;
    }

    private static <T extends TL_iv.PageBlock> T block(T block, TL_iv.RichText text) {
        block.text = text;
        return block;
    }

    private static TL_iv.PageBlock paragraph(String text) {
        return block(new TL_iv.pageBlockParagraph(), plain(text));
    }

    private static <T extends TL_iv.PageBlock> T caption(T block, TL_iv.RichText text) {
        block.caption = new TL_iv.PageCaption();
        block.caption.text = text;
        block.caption.credit = new TL_iv.textEmpty();
        return block;
    }

    private static TL_iv.RichMessage message(TL_iv.PageBlock... blocks) {
        var message = new TL_iv.RichMessage();
        message.blocks.addAll(Arrays.asList(blocks));
        return message;
    }

    @Test
    public void newsPost() {
        // a heading, a paragraph, photos with a caption full of links, the next item
        var slideshow = caption(new TL_iv.pageBlockSlideshow(), concat(plain("Фото: "), style(new TL_iv.textUrl(), "EXAMPLE.ORG"), plain(", "), style(new TL_iv.textUrl(), "Світлина")));
        slideshow.items.add(caption(new TL_iv.pageBlockPhoto(), new TL_iv.textEmpty()));
        slideshow.items.add(caption(new TL_iv.pageBlockPhoto(), new TL_iv.textEmpty()));
        assertEquals("Школа отримає 4 нові автобуси | Ключі передали директорці та водіям. | [photo] | [photo] | Фото: EXAMPLE.ORG, Світлина | Бібліотека купила 10 тисяч книжок",
                RichMessageText.of(message(
                        block(new TL_iv.pageBlockHeading2(), style(new TL_iv.textBold(), "Школа отримає 4 нові автобуси")),
                        paragraph("Ключі передали директорці та водіям."),
                        slideshow,
                        new TL_iv.pageBlockDivider(),
                        paragraph("Бібліотека купила 10 тисяч книжок"))));
    }

    @Test
    public void everyInlineTextIsKept() {
        var emoji = new TL_iv.textCustomEmoji();
        emoji.alt = "🔥";
        var math = new TL_iv.textMath();
        math.source = "x^2";
        var diff = new TL_iv.textDiff();
        diff.text = plain("new");
        diff.old_text = plain("old");
        assertEquals("@anna #kyiv https://a.b marked hidden 🔥 x^2 new tomorrow",
                RichMessageText.plain(concat(
                        style(new TL_iv.textMention(), "@anna"), plain(" "), style(new TL_iv.textHashtag(), "#kyiv"), plain(" "),
                        style(new TL_iv.textAutoUrl(), "https://a.b"), plain(" "), style(new TL_iv.textMarked(), "marked"), plain(" "),
                        style(new TL_iv.textSpoiler(), "hidden"), plain(" "), emoji, plain(" "), math, plain(" "), diff, plain(" "),
                        style(new TL_iv.textDate(), "tomorrow"), new TL_iv.textImage(), new TL_iv.textEmpty())));
        assertEquals("", RichMessageText.plain(null));
    }

    @Test
    public void lists() {
        var list = new TL_iv.pageBlockList();
        var first = new TL_iv.TL_pageListItemText();
        first.text = plain("milk");
        var second = new TL_iv.TL_pageListItemText();
        second.text = plain("bread");
        second.checkbox = second.checked = true;
        var third = new TL_iv.TL_pageListItemBlocks();
        third.checkbox = true;
        third.blocks.add(paragraph("eggs"));
        third.blocks.add(paragraph("ten"));
        list.items.addAll(Arrays.asList(first, second, third));
        assertEquals("• milk | • [x] bread | • [ ] eggs | ten", RichMessageText.of(message(list)));

        var ordered = new TL_iv.pageBlockOrderedList();
        var one = new TL_iv.TL_pageListOrderedItemBlocks();
        one.blocks.add(paragraph("start"));
        var two = new TL_iv.TL_pageListOrderedItemText();
        two.num = "5";
        two.text = plain("go on");
        ordered.items.addAll(Arrays.asList(one, two));
        assertEquals("1. start | 5. go on", RichMessageText.of(message(ordered)));
        assertEquals("Plan | 1. start | 5. go on", RichMessageText.of(message(paragraph("Plan"), ordered)));
    }

    @Test
    public void nestedBlocks() {
        var group = new TL_iv.pageBlockGroup();
        group.blocks.add(paragraph("in a group"));
        var details = new TL_iv.pageBlockDetails();
        details.title = plain("More");
        details.blocks.add(paragraph("collapsed"));
        var quote = new TL_iv.pageBlockBlockquoteBlocks();
        quote.blocks.add(paragraph("quoted"));
        quote.caption = plain("Author");
        var simple = new TL_iv.pageBlockBlockquote();
        simple.text = plain("said");
        simple.caption = plain("Somebody");
        assertEquals("in a group | More | collapsed | quoted | Author | said | Somebody", RichMessageText.of(message(group, details, quote, simple)));
    }

    @Test
    public void table() {
        var table = new TL_iv.pageBlockTable();
        table.title = plain("Rates");
        for (var values : new String[][]{{"USD", "42.1"}, {"", ""}, {"EUR", ""}}) {
            var row = new TL_iv.pageTableRow();
            for (var value : values) {
                var cell = new TL_iv.pageTableCell();
                cell.text = plain(value);
                row.cells.add(cell);
            }
            table.rows.add(row);
        }
        assertEquals("Rates | USD; 42.1 | EUR;", RichMessageText.of(message(table)));
    }

    @Test
    public void files() {
        var name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = "report.pdf";
        var document = new TLRPC.TL_document();
        document.id = 7;
        document.attributes.add(name);
        var file = caption(new TL_iv.pageBlockDocument(), plain("Annual"));
        file.document_id = 7;
        var unknown = new TL_iv.pageBlockAudio();
        unknown.audio_id = 8;
        var message = message(file, unknown);
        message.documents.add(document);
        assertEquals("[file: report.pdf] Annual | [audio]", RichMessageText.of(message));
    }

    @Test
    public void partAndEmpty() {
        var part = message(paragraph("Beginning"));
        part.part = true;
        assertEquals("Beginning …", RichMessageText.of(part));
        assertEquals("", RichMessageText.of(message(new TL_iv.pageBlockDivider(), paragraph("  "), new TL_iv.pageBlockUnsupported(), null)));
    }

    @Test
    public void articleOfAPage() {
        var page = new TL_iv.TL_page();
        page.blocks.add(block(new TL_iv.pageBlockTitle(), plain("Title")));
        page.blocks.add(paragraph("Text"));
        assertEquals("Title | Text", RichMessageText.of(page));
    }
}

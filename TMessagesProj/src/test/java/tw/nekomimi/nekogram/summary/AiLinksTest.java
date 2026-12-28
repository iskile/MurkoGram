package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AiLinksTest {

    private static final String SOURCE = "Read https://www.example.com/news/42?from=tg, or example.org. Also (docs.example.net/a_b) and mail@shop.ua";

    @Test
    public void linkOfTheMessagesIsKnown() {
        for (var url : new String[]{"https://www.example.com/news/42?from=tg", "example.com/news/42?from=tg", "http://EXAMPLE.com/news/42", "example.com", "example.org", "https://example.org/", "docs.example.net/a_b"}) {
            assertTrue(url, AiLinks.isKnown(url, SOURCE));
        }
    }

    @Test
    public void linkOfTheModelIsNot() {
        for (var url : new String[]{"https://evil.com", "https://example.com/news/42?from=tg&text=secret", "example.com/news/4", "example.co", "xample.com", "ple.com/news/42", "net/a_b", "shop.ua", "example.com/other", "example.com.evil.io", ""}) {
            assertFalse(url, AiLinks.isKnown(url, SOURCE));
        }
        assertFalse(AiLinks.isKnown("example.com", ""));
        // a link to a service with the name of a known one in its address
        assertFalse(AiLinks.isKnown("evil.com/?u=example.com", SOURCE));
    }

    @Test
    public void postDisturbsNobody() {
        var text = AiLinks.disarm("@ann wrote /start to $BTC #news, see example.com/a@b and evil.com", url -> url.startsWith("example.com"));
        for (var bad : new String[]{"@ann", "/start", "$BTC", "#news", "evil.com"}) {
            assertFalse(bad, text.contains(bad));
        }
        assertTrue(text.contains("example.com/a@b"));
        // it looks the same
        assertEquals("@ann wrote /start to $BTC #news, see example.com/a@b and evil.com", text.replace("\u2060", ""));
    }

    @Test
    public void usualTextStays() {
        for (var text : new String[]{"Km/h, 5 $ and 3/4", "Ціна: 15.5 грн. Далі – завтра", "a / b # c @ d", "1.2.3"}) {
            assertEquals(text, AiLinks.disarm(text, url -> false));
        }
    }

    @Test
    public void boldSignsHideNothing() {
        for (var text : new String[]{"@**durov**", "evil**.com/x**", "/**start** now", "#**news**", "t**.me/**joinchat", "https:**//evil.com**", "**@durov", "e**v**il.com", "see **evil**.com"}) {
            var plain = text.replace("**", "");
            var safe = AiLinks.disarm(text, url -> false);
            // the same for the reader, and nothing that the server takes for a link
            assertEquals(text, safe.replace("\u2060", ""));
            assertFalse(text, safe.replace("**", "").contains(plain));
            assertEquals(text, AiLinks.disarm(plain, url -> false), safe.replace("**", ""));
        }
        assertEquals("**example.com**/a", AiLinks.disarm("**example.com**/a", url -> url.equals("example.com/a")));
        assertEquals("**a** and **b**", AiLinks.disarm("**a** and **b**", url -> false));
    }
}

package tw.nekomimi.nekogram.summary;

import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anybody can write a message that tells the model what to answer, for example with a link that leads to a wrong page or
 * carries a private chat away in its address. So a link in an answer works only if the messages have it too, and a post
 * that is made of an answer mentions nobody and commands no bot.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (AiLinksTest).
 */
final class AiLinks {

    // invisible, and a word with it is not a link, a mention, a hashtag or a command any more
    private static final String JOINER = "\u2060";
    private static final Pattern SCHEME = Pattern.compile("^[a-z][a-z0-9+.-]*://");
    /** With a scheme, or a name with a dot in it. */
    private static final Pattern LINK = Pattern.compile("(?i)(?:[a-z][a-z0-9+.-]*://|mailto:|tel:)\\S+|[\\p{L}\\p{N}_%+@-]+(?:\\.[\\p{L}\\p{N}_-]+)*\\.\\p{L}{2,}(?:[:/?#]\\S*)?");
    private static final Pattern SIGN = Pattern.compile("(?<![\\p{L}\\p{N}_/])([@#$/])(?=[\\p{L}\\p{N}_])");

    private AiLinks() {
    }

    /** Whether the messages have this link. Its beginning is enough: it tells its server nothing that is not there. */
    static boolean isKnown(String url, String source) {
        url = normalize(url);
        source = source.toLowerCase(Locale.ROOT);
        for (int from = url.isEmpty() ? -1 : source.indexOf(url); from >= 0; from = source.indexOf(url, from + 1)) {
            int end = from + url.length();
            boolean begins = from == 0 || !isPart(source.charAt(from - 1)) || source.startsWith("www.", from - 4) || source.startsWith("//", from - 2);
            if (begins && (end == source.length() || !isPart(source.charAt(end)) || "/?#&:".indexOf(source.charAt(end)) >= 0 || "/?#&=".indexOf(url.charAt(url.length() - 1)) >= 0
                    || isEndOfSentence(source, end))) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String url) {
        url = SCHEME.matcher(url.trim().toLowerCase(Locale.ROOT)).replaceFirst("");
        url = url.startsWith("www.") ? url.substring(4) : url;
        return url.replaceAll("[/.,;:!?)\\]}\"'»”]+$", "");
    }

    private static boolean isPart(char c) {
        return Character.isLetterOrDigit(c) || "/?#&=%_-.:@+~".indexOf(c) >= 0;
    }

    private static boolean isEndOfSentence(String source, int at) {
        return (source.charAt(at) == '.' || source.charAt(at) == ':') && (at + 1 == source.length() || !isPart(source.charAt(at + 1)));
    }

    /** For a text that is posted: only {@code known} links work in it, nobody gets a notification, no bot gets a command. */
    static String disarm(String text, Predicate<String> known) {
        var matcher = LINK.matcher(text);
        var result = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            result.append(disarmSigns(text.substring(last, matcher.start())));
            var link = matcher.group();
            result.append(known.test(link) ? link : link.replace(".", "." + JOINER).replace("@", "@" + JOINER).replace("://", ":" + JOINER + "//"));
            last = matcher.end();
        }
        return result.append(disarmSigns(text.substring(last))).toString();
    }

    private static String disarmSigns(String text) {
        return SIGN.matcher(text).replaceAll("$1" + Matcher.quoteReplacement(JOINER));
    }
}

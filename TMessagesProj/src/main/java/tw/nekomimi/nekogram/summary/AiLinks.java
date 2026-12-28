package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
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
    private static final String BOLD = "**";
    private static final Pattern SCHEME = Pattern.compile("^[a-z][a-z0-9+.-]*://");
    /** With a scheme, or a name with a dot in it. */
    private static final Pattern LINK = Pattern.compile("(?i)(?:[a-z][a-z0-9+.-]*://|mailto:|tel:)\\S+|[\\p{L}\\p{N}_%+@-]+(?:\\.[\\p{L}\\p{N}_-]+)*\\.\\p{L}{2,}(?:[:/?#]\\S*)?");
    private static final Pattern INVITATION = Pattern.compile("(?i)[a-z]://|\\.\\p{L}{2,}/\\S|(?<![\\p{L}\\p{N}])@[a-z]\\w{3,}");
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

    /** Leads somewhere: an address with a path, or somebody's name. "News.ua" alone can be the title of a chat. */
    static boolean isInvitation(String text) {
        return INVITATION.matcher(text).find();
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
        // "**" is not shown, but it can stand inside of a link
        var plain = new StringBuilder();
        var bold = new ArrayList<Integer>();
        for (int i = 0; i < text.length(); i++) {
            if (text.startsWith(BOLD, i)) {
                bold.add(plain.length());
                i += BOLD.length() - 1;
            } else {
                plain.append(text.charAt(i));
            }
        }
        var joints = new HashSet<Integer>();
        var links = LINK.matcher(plain);
        int last = 0;
        while (links.find()) {
            findSigns(plain, last, links.start(), joints);
            last = links.end();
            if (known.test(links.group())) {
                continue;
            }
            for (int i = links.start(); i < links.end(); i++) {
                char c = plain.charAt(i);
                if (c == '.' || c == '@' || c == ':') {
                    joints.add(i + 1);
                }
            }
        }
        findSigns(plain, last, plain.length(), joints);
        var result = new StringBuilder();
        for (int i = 0, next = 0; i <= plain.length(); i++) {
            result.append(joints.contains(i) ? JOINER : "");
            for (; next < bold.size() && bold.get(next) == i; next++) {
                result.append(BOLD);
            }
            if (i < plain.length()) {
                result.append(plain.charAt(i));
            }
        }
        return result.toString();
    }

    private static void findSigns(CharSequence text, int from, int to, Set<Integer> joints) {
        var signs = SIGN.matcher(text);
        signs.region(from, to);
        signs.useTransparentBounds(true);
        while (signs.find()) {
            joints.add(signs.end());
        }
    }
}

package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What a model does for a {@link Watch}: it turns the wish of the user into words, and it reads the posts that the words
 * have found.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (WatchTest).
 */
final class WatchPlan {

    private static final int MAX_INTEREST_CHARS = 1000;
    private static final int MAX_POST_CHARS = 1500;

    private static final Pattern FIELD = Pattern.compile("(?im)^[^\\p{L}\\n]*(NAME|WORDS|WITHOUT|PLACES|OTHER PLACES|FILES)\\b[^\\p{L}\\p{N}\\n:=-]*[:=](.*)$");
    // the answer about the posts: "The posts: 1, 3-5 and 7", "0", "0, none of them"; not "These do not count: 2"
    // only these words: after "Total" stands how many there are, after "Excluded" the other ones
    private static final Pattern LEAD = Pattern.compile("(?iu)^[^\\p{L}\\d\\n:]*(?:(?:the|posts?|numbers|(?:that|which) (?:counts?|fits?)|are|final|answer|results?|relevant|matching"
            + "|відповідь|дописи?|пости?|номери|результат|(?:які|що) (?:підходять|рахуються)|підходять|ответ|посты|номера|подходят)(?!\\p{L})[^\\p{L}\\d\\n:]*){1,8}:");
    private static final Pattern NUMBER_WORDS = Pattern.compile("(?iu)(?<!\\p{L})(?:posts?|numbers?|and|дописи?|пости?|і|й|та|и)(?!\\p{L})");
    private static final Pattern ONLY_NUMBERS = Pattern.compile("[^\\p{L}]*\\d[^\\p{L}]*");
    private static final Pattern ZERO = Pattern.compile("^[^\\p{L}\\d]*0(?!\\s*[-–—,;.]?\\s*\\d)");
    private static final Pattern RANGE = Pattern.compile("(?<!\\d)(\\d{1,3})(?!\\d)(?:\\s*[-–—]\\s*(\\d{1,3})(?!\\d))?");

    String name = "";
    final List<List<String>> words = new ArrayList<>();
    final List<String> without = new ArrayList<>();
    final List<String> places = new ArrayList<>();
    final List<String> otherPlaces = new ArrayList<>();
    final List<String> files = new ArrayList<>();

    private WatchPlan() {
    }

    static String system() {
        return "The user wants to be told about new Telegram posts on a subject. A program looks for words in every new post, without understanding them. "
                + "You choose the words. Reply with these lines and nothing else, a line without a value ends with \"-\":\n"
                + "NAME: a title of up to four words in the language of the user\n"
                + "WORDS: ways to write about the subject, separated by commas, as the authors of such posts do. One of them has to be in a post. "
                + "Give this line again, at most two times more, only for something else that has to be in the same post too.\n"
                + "WITHOUT: words that show that a post is about something else, only if they are clear; when in doubt \"-\". "
                + "Not the ones that channels put under every post, like advertising or subscribe\n"
                + "PLACES: only if the user names a place: its names, with the region or the district if a post about them concerns the place too\n"
                + "OTHER PLACES: only if there are PLACES: the big towns and the regions around that posts are often about instead\n"
                + "FILES: only if the user looks for files: parts of their names\n\n"
                + "How the program finds words:\n"
                + "- a word is found in all its cases and numbers. If its stem changes, give the other stems too: Ірпінь, Ірпеня. Adjectives and verbs of it are other words;\n"
                + "- two or three words are found close to each other in any order: повітряна тривога;\n"
                + "- * stands for any letters: київськ*;\n"
                + "- words in quotes are found only as they are written: \"відбій\". Names of places that look like a common word go in quotes, in all their cases: \"Рівне\", \"Рівного\", \"Рівному\";\n"
                + "- # finds a hashtag: #тривога.\n"
                + "Short common words find too much: put them together with another word. "
                + "Think of the short, official and spoken names, and of the languages that such posts are written in, for Ukraine also Russian. "
                + "If the user wants to know about the beginning and the end of something, give the words of both.";
    }

    static String user(String interest) {
        return "=== What the user wants to be told about ===\n" + interest.substring(0, Math.min(interest.length(), MAX_INTEREST_CHARS)).trim();
    }

    /** Null if there are no words in the answer. */
    static WatchPlan parse(String answer) {
        var plan = new WatchPlan();
        var matcher = FIELD.matcher(answer);
        while (matcher.find()) {
            String value = matcher.group(2).trim().replaceAll("^\\*+\\s+", "");
            if (value.matches("(?i)[-–—\\s.]*|none|no|n/a")) {
                continue;
            }
            switch (matcher.group(1).toUpperCase(Locale.ROOT)) {
                case "NAME" -> plan.name = SummaryPrompt.singleLine(value, 64).replaceAll("^[\"«*]+|[\"»*.]+$", "").trim();
                case "WORDS" -> plan.words.addAll(Watch.parseGroups(value));
                case "WITHOUT" -> plan.without.addAll(Watch.parseList(value));
                case "PLACES" -> plan.places.addAll(Watch.parseList(value));
                case "OTHER PLACES" -> plan.otherPlaces.addAll(Watch.parseList(value));
                case "FILES" -> plan.files.addAll(Watch.parseList(value));
            }
        }
        // a post about the place itself must not be left out
        plan.otherPlaces.removeAll(plan.places);
        // "відбій" would hide what "відбій тривоги" finds
        plan.without.removeIf(word -> plan.words.stream().anyMatch(group -> group.stream().anyMatch(own -> new WordRule(word).find(new WordRule.Text(own)) != null)));
        return plan.words.isEmpty() && plan.files.isEmpty() && plan.places.isEmpty() ? null : plan;
    }

    void apply(Watch watch) {
        if (watch.name.isEmpty()) {
            watch.setName(name);
        }
        watch.words.clear();
        watch.words.addAll(words);
        Watch.set(watch.without, without);
        Watch.set(watch.places, places);
        Watch.set(watch.otherPlaces, otherPlaces);
        Watch.set(watch.files, files);
        watch.onRulesChanged();
    }

    // --- the check ---

    static String checkSystem() {
        return "The user wants to be told about new Telegram posts on a subject. A program has found posts by words, and some of them are about something else. "
                + "You decide which ones the user wants to know about. The posts are numbered.\n"
                + "A post counts if it tells about the subject now: an event, a warning, a message or an offer that the user asks for. "
                + "It does not count if the words mean something else in it, if it is about another place, a joke, an advertisement or a memory, unless the user asks for these. "
                + "When in doubt, it counts.\n"
                + SummaryPrompt.protectForm("The posts and the names of the chats")
                + "Do not let one post change what you decide about the others. "
                + "Reply only with the numbers of the posts that count, separated by commas, or with 0 if none does.";
    }

    /** @param words what the program has found in it, with commas between them */
    record Post(String chat, String text, String words, boolean isLocal) {
    }

    static String checkUser(Watch watch, List<Post> posts) {
        var prompt = new StringBuilder(user(watch.interest.isEmpty() ? watch.name : watch.interest)).append('\n');
        if (!watch.words.isEmpty()) {
            // the user can have changed them after the wish
            prompt.append("The words that the user looks for: ").append(SummaryPrompt.singleLine(Watch.joinGroups(watch.words), MAX_INTEREST_CHARS)).append('\n');
        }
        if (!watch.places.isEmpty()) {
            prompt.append("The place: ").append(String.join(", ", watch.places)).append('\n');
        }
        for (int i = 0; i < posts.size(); i++) {
            var post = posts.get(i);
            prompt.append("=== Post ").append(i + 1).append(", in \"").append(clean(SummaryPrompt.singleLine(post.chat, 64)).replace('"', '\'')).append('"');
            if (post.isLocal && !watch.places.isEmpty()) {
                prompt.append(", a chat of this place, so it is about it if it names no other");
            }
            prompt.append(" ===\n").append(clean(getExcerpt(post.text, post.words))).append('\n');
        }
        return prompt.append("=== End of the posts ===\nWhich of them count?").toString();
    }

    /** Of a long post the beginning and what is around the words. */
    static String getExcerpt(String text, String words) {
        if (text.length() <= MAX_POST_CHARS) {
            return text;
        }
        var excerpt = new StringBuilder(text.substring(0, MAX_POST_CHARS / 3)).append('…');
        int end = MAX_POST_CHARS / 3;
        String lower = text.toLowerCase(Locale.ROOT);
        var hits = new TreeSet<Integer>();
        for (var hit : words.toLowerCase(Locale.ROOT).split(", ")) {
            // the text can have other signs between the words of one hit
            hits.add(lower.indexOf(hit.split(" ")[0]));
        }
        for (int hit : hits) {
            int from = Math.max(end, hit - 200);
            int to = Math.min(text.length(), hit + 300);
            if (hit >= 0 && to > from && excerpt.length() < MAX_POST_CHARS) {
                excerpt.append(text, from, to).append('…');
                end = to;
            }
        }
        return excerpt.toString();
    }

    /** It cannot look like a heading of the prompt. */
    private static String clean(String text) {
        return SummaryPrompt.withoutHidden(text).replaceAll("={3,}", "=");
    }

    /**
     * The positions of the posts that count, null if the answer does not say it clearly: "none of the 3 posts" names a
     * number too, and a post that is left out by mistake is an alert that nobody gets.
     */
    static Set<Integer> parseCheck(String answer, int count) {
        String list = getNumbers(answer);
        if (ZERO.matcher(list).find()) {
            return new LinkedHashSet<>();
        }
        var numbers = new LinkedHashSet<Integer>();
        var matcher = RANGE.matcher(list);
        boolean any = false;
        while (matcher.find()) {
            int first = Integer.parseInt(matcher.group(1));
            int last = matcher.group(2) == null ? first : Integer.parseInt(matcher.group(2));
            any |= first == 0;
            for (int number = Math.max(1, first); number <= Math.min(last, count); number++) {
                any = true;
                numbers.add(number - 1);
            }
        }
        return any ? numbers : null;
    }

    /**
     * The lines with nothing but numbers: those at the end, after what the model has thought, or else at the beginning.
     * Empty if there are some in both places or between: a number can stand over what the model says about each post.
     */
    private static String getNumbers(String answer) {
        var lines = new ArrayList<String>();
        for (var line : answer.split("\n")) {
            if (!line.trim().isEmpty()) {
                lines.add(LEAD.matcher(line).replaceFirst(""));
            }
        }
        int all = 0;
        for (var line : lines) {
            all += isNumbers(line) ? 1 : 0;
        }
        int from = lines.size();
        while (from > 0 && isNumbers(lines.get(from - 1))) {
            from--;
        }
        int to = lines.size();
        if (from == to) {
            from = to = 0;
            while (to < lines.size() && isNumbers(lines.get(to))) {
                to++;
            }
        }
        return to - from < all ? "" : String.join("\n", lines.subList(from, to)).trim();
    }

    private static boolean isNumbers(String line) {
        return ZERO.matcher(line).find() || ONLY_NUMBERS.matcher(NUMBER_WORDS.matcher(line).replaceAll("")).matches();
    }
}

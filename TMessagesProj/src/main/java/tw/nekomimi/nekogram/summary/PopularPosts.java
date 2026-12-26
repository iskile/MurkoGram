package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import tw.nekomimi.nekogram.summary.SummaryPrompt.Entry;

/**
 * Finds the posts that got much more attention than is usual in their chat. They are marked in the prompt, and the
 * marks in the answer tell which post a line is about: the figures and the links come from here, never from the model.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (PopularPostsTest).
 */
public class PopularPosts {

    /** With fewer messages there is nothing to compare with. */
    private static final int MIN_POSTS = 5;
    private static final int MIN_GROUP_MESSAGES = 20;
    private static final int MAX_MARKS = 5;
    private static final int MAX_GROUP_MARKS = 3;
    /** Reposted 1.7 times as often as usual, or 2.7 times as many reactions. */
    private static final double MIN_SCORE = 1;
    /** Views are compared with the posts around: they grow with time. */
    private static final int NEIGHBOURS = 5;

    // small models change the brackets and write the letter in the language of the chat
    private static final Pattern MARK = Pattern.compile("[{\\[]\\s*[PpРрПп]\\s*(\\d{1,2})\\s*[}\\]]:?\\s*");

    /** A line of the answer about marked posts. */
    public static class Line {
        /** With the bullet, without the marks. */
        public final String text;
        /** 0 if the line is about several posts. */
        public final int label;
        /** The first one of the posts. */
        public final int firstLabel;

        Line(String text, int label, int firstLabel) {
            this.text = text;
            this.label = label;
            this.firstLabel = firstLabel;
        }
    }

    public static class Answer {
        public final List<Line> top = new ArrayList<>();
        public String rest = "";
    }

    static String mark(int label) {
        return "{P" + label + "} ";
    }

    /** A message cannot pretend to be a marked one. */
    static String withoutMarks(String text) {
        return text.indexOf('{') < 0 && text.indexOf('[') < 0 ? text : MARK.matcher(text).replaceAll("($1) ");
    }

    /** An answer without the marks. */
    public static String plain(String answer) {
        return MARK.matcher(answer).replaceAll("");
    }

    /**
     * Sets {@link Entry#label} of the messages that stand out, 1 for the oldest one, and 0 for the others.
     *
     * @param type see {@link SummaryPrompt.Chat#type}; there are no such messages in private chats
     * @return how many there are
     */
    public static int mark(List<Entry> entries, String type) {
        var posts = new ArrayList<Entry>();
        for (var entry : entries) {
            entry.label = 0;
            if (!entry.service) {
                posts.add(entry);
            }
        }
        boolean channel = "channel".equals(type);
        if (!channel && !"group".equals(type) && !"forum topic".equals(type) || posts.size() < (channel ? MIN_POSTS : MIN_GROUP_MESSAGES)) {
            return 0;
        }
        Collections.sort(posts, (a, b) -> Integer.compare(a.id, b.id));
        var scores = channel ? scorePosts(posts) : scoreMessages(posts);
        var order = new ArrayList<Integer>();
        for (int i = 0; i < scores.length; i++) {
            if (scores[i] >= MIN_SCORE) {
                order.add(i);
            }
        }
        Collections.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
        int max = channel ? Math.min(MAX_MARKS, posts.size() / MIN_POSTS) : MAX_GROUP_MARKS;
        var chosen = new ArrayList<>(order.subList(0, Math.min(max, order.size())));
        Collections.sort(chosen);
        for (int i = 0; i < chosen.size(); i++) {
            posts.get(chosen.get(i)).label = i + 1;
        }
        return chosen.size();
    }

    /**
     * Reposts and reactions are taken per view, so an old post has no advantage over a fresh one. A repost costs more
     * than a reaction and says more. The constants keep a few reactions in a small channel from looking like a success.
     */
    private static double[] scorePosts(List<Entry> posts) {
        int count = posts.size();
        var forwards = new double[count];
        var reactions = new double[count];
        for (int i = 0; i < count; i++) {
            var post = posts.get(i);
            int views = Math.max(1, post.views);
            forwards[i] = (double) post.forwards / views;
            reactions[i] = (double) post.reactions / views;
        }
        double usualForwards = median(forwards);
        double usualReactions = median(reactions);
        var scores = new double[count];
        for (int i = 0; i < count; i++) {
            var post = posts.get(i);
            int from = Math.max(0, i - NEIGHBOURS);
            int to = Math.min(count, i + NEIGHBOURS + 1);
            var views = new double[to - from];
            for (int j = from; j < to; j++) {
                views[j - from] = posts.get(j).views;
            }
            scores[i] = 2 * ratio(post.forwards, usualForwards * post.views, 3)
                    + ratio(post.reactions, usualReactions * post.views, 10)
                    + 0.5 * ratio(post.views, median(views), 50);
        }
        return scores;
    }

    /** Messages of a group have no views, and most have no reactions either. */
    private static double[] scoreMessages(List<Entry> messages) {
        var replies = new HashMap<Integer, Integer>();
        for (var message : messages) {
            if (message.replyToId != 0) {
                replies.merge(message.replyToId, 1, Integer::sum);
            }
        }
        int count = messages.size();
        var replied = new int[count];
        double allReactions = 0, allReplies = 0;
        for (int i = 0; i < count; i++) {
            var message = messages.get(i);
            replied[i] = Math.max(message.replies, replies.getOrDefault(message.id, 0));
            allReactions += message.reactions;
            allReplies += replied[i];
        }
        var scores = new double[count];
        for (int i = 0; i < count; i++) {
            scores[i] = ratio(messages.get(i).reactions, allReactions / count, 2) + ratio(replied[i], allReplies / count, 2);
        }
        return scores;
    }

    private static double ratio(double value, double usual, double smooth) {
        return Math.log((value + smooth) / (usual + smooth));
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }

    /**
     * Takes the lines about the marked posts out of an answer.
     *
     * @param labels   the marks that were in the prompt, any other one is only removed
     * @param headings the titles these lines get later: a model adds the same ones on its own
     */
    public static Answer arrange(String text, Set<Integer> labels, String... headings) {
        var answer = new Answer();
        var used = new ArrayList<Integer>();
        var rest = new StringBuilder();
        for (var line : text.split("\n", -1)) {
            var matcher = MARK.matcher(line);
            var found = new ArrayList<Integer>();
            boolean known = false;
            while (matcher.find()) {
                int label = Integer.parseInt(matcher.group(1));
                if (labels.contains(label)) {
                    known = true;
                    if (!used.contains(label)) {
                        used.add(label);
                        found.add(label);
                    }
                }
            }
            // no message has them in curly brackets, see withoutMarks
            line = known ? line : line.replaceAll("\\{P\\d{1,2}\\}\\s*", "");
            if (known) {
                line = matcher.replaceAll("").replaceAll("\\s+([.,;:])", "$1").trim();
            }
            var words = line.replaceFirst("^[•\\-*–—\\s]+", "").trim();
            if (known && words.isEmpty() || !labels.isEmpty() && isHeading(words, headings)) {
                continue;
            }
            if (found.isEmpty()) {
                rest.append(line).append('\n');
            } else {
                answer.top.add(new Line("• " + words, found.size() == 1 ? found.get(0) : 0, found.get(0)));
            }
        }
        answer.rest = rest.toString().replaceAll("\n{3,}", "\n\n").trim();
        return answer;
    }

    private static boolean isHeading(String line, String[] headings) {
        var name = line.endsWith(":") ? line.substring(0, line.length() - 1).trim() : line;
        for (var heading : headings) {
            if (name.equalsIgnoreCase(heading)) {
                return true;
            }
        }
        return false;
    }
}

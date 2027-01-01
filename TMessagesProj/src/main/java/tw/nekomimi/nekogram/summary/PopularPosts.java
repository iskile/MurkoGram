package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import tw.nekomimi.nekogram.summary.SummaryPrompt.Entry;

/**
 * Finds the posts that got much more attention than is usual in their chat. They are marked in the prompt, see
 * {@link MessageMarks}.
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

    /**
     * Sets {@link Entry#popular} of the messages that stand out.
     *
     * @param type see {@link SummaryPrompt.Chat#type}; there are no such messages in private chats
     * @return how many there are
     */
    public static int mark(List<Entry> entries, String type) {
        var posts = new ArrayList<Entry>();
        for (var entry : entries) {
            entry.popular = false;
            if (!entry.service && !entry.context && !entry.aside) {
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
        var chosen = order.subList(0, Math.min(max, order.size()));
        for (int position : chosen) {
            posts.get(position).popular = true;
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
}

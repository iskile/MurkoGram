package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Finds what the other channels of the user write about the subject of one message: in the days around it, and for a story
 * that goes on for years also what a precise search finds in all the time. Without it the question is answered from the
 * chat of the message, so nothing here is an error for the answer. UI thread.
 */
final class PostsAbout {

    /** The message that the question is about. @param sourceId the channel that it is forwarded from, 0 if it is not */
    record About(long dialogId, int date, String text, String selected, long sourceId, int sourceMessage) {
    }

    /** What is found, and where it was looked for. */
    static final class Found {
        /** The most useful ones first, old ones among them. */
        final List<TLRPC.Message> messages = new ArrayList<>();
        final List<TLRPC.User> users = new ArrayList<>();
        final List<TLRPC.Chat> chats = new ArrayList<>();
        /** Empty if the model sees nothing to look for. */
        final List<String> words = new ArrayList<>();
        List<SearchPlan.Range> times = Collections.emptyList();
        /** Have been looked for in all the time. */
        final List<String> past = new ArrayList<>();
        /** Telegram asks to wait: not all has been looked for. */
        boolean refused;
        /** Nothing could be looked for. */
        String error;
    }

    private record Key(long dialogId, int id) {
    }

    private record Step(String words, SearchPlan.Range time, boolean past) {
    }

    private static final class Post {
        final TLRPC.Message message;
        final long dialogId;
        final String text;
        int score;
        // by the words that find nothing but the subject
        boolean precise;

        Post(TLRPC.Message message, long dialogId, String text) {
            this.message = message;
            this.dialogId = dialogId;
            this.text = text;
        }

        int getDate() {
            return message.date;
        }
    }

    // that many posts are read, a third of them can be old ones; more of them by a model in the cloud
    private static final int MAX_POSTS_DEVICE = 9;
    private static final int FOUND_BY_WORDS = 100;
    // of the ones that are compared with each other
    private static final int MAX_COMPARED = 200;
    // what goes on now is not older, see SearchPlan.getNow
    private static final int NOW_SECONDS = 7 * 24 * 60 * 60;

    private final int account;
    private final AiClient.Target target;
    private final About about;
    private final String question;
    private final String earlier;
    // the time that the user has chosen, 0 without a limit
    private final int from;
    private final int to;
    private final boolean timed;
    private final Consumer<String> onProgress;
    private final Consumer<Found> onFound;

    private SearchPlan plan;
    private final ArrayList<String> sets = new ArrayList<>();
    // there was nothing about "now"
    private boolean widened;
    private final Found result = new Found();
    private final ArrayDeque<Step> queue = new ArrayDeque<>();
    private final LinkedHashMap<Key, Post> near = new LinkedHashMap<>();
    private final LinkedHashMap<Key, Post> old = new LinkedHashMap<>();
    private final Map<Long, TLRPC.User> users = new HashMap<>();
    private final Map<Long, TLRPC.Chat> chats = new HashMap<>();
    private int answered;
    private int requestToken;
    private AiClient.Task aiTask;
    private boolean cancelled;

    /**
     * @param plan  of the search in the chat, null if there was none: then a model is asked for the words here
     * @param timed the user has chosen the time, what the question says about it does not count
     */
    PostsAbout(int account, AiClient.Target target, About about, String question, String earlier, SearchPlan plan, int from, int to, boolean timed, Consumer<String> onProgress, Consumer<Found> onFound) {
        this.account = account;
        this.target = target;
        this.about = about;
        this.question = question;
        this.earlier = earlier;
        this.plan = plan;
        this.from = from;
        this.to = to;
        this.timed = timed;
        this.onProgress = onProgress;
        this.onFound = onFound;
    }

    void cancel() {
        cancelled = true;
        if (requestToken != 0) {
            ConnectionsManager.getInstance(account).cancelRequest(requestToken, true);
            requestToken = 0;
        }
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
    }

    void find() {
        if (plan != null && plan.channels != null) {
            addSearches(plan.channels);
            return;
        }
        onProgress.accept(LocaleController.getString(R.string.AiAskPlanning));
        ChannelLanguages.getNames(account, languages -> {
            if (cancelled) {
                return;
            }
            long now = ConnectionsManager.getInstance(account).getCurrentTime();
            var system = SearchPlan.systemForPosts(SearchPlan.getMaxChannelWords(languages.size()), languages, true);
            aiTask = AiClient.complete(target, system, SearchPlan.userForPosts(now, TimeZone.getDefault(), earlier, question, Collections.emptyList()), (answer, error) -> {
                if (cancelled) {
                    return;
                }
                aiTask = null;
                if (answer == null) {
                    result.error = LocaleController.getString(R.string.AiAskChannelsFailed);
                    onFound.accept(result);
                    return;
                }
                // the words of the question alone would find anything
                plan = SearchPlan.parse(answer.getText(), question, "", Collections.emptyList(), Collections.emptyList(), TimeZone.getDefault());
                if (timed) {
                    plan.ignoreTime();
                }
                plan.limit(from, to, (int) now, TimeZone.getDefault());
                addSearches(plan.words);
            });
        });
    }

    private void addSearches(List<String> words) {
        int present = getPresent();
        // what others write about it on the same days can have only the precise words
        sets.addAll(plan.past);
        for (var set : words) {
            if (!sets.contains(set)) {
                sets.add(set);
            }
        }
        if (plan.now) {
            result.times = Collections.singletonList(new SearchPlan.Range(present - NOW_SECONDS, 0));
            result.past.addAll(plan.past);
        } else if (plan.getTime() != null) {
            // only this time
            result.times = plan.getTimes();
        } else {
            result.times = SearchPlan.getDaysAround(about.date, present, plan.latest, TimeZone.getDefault());
            // the user wants all the time, whatever the model thinks of it
            result.past.addAll(!timed || !plan.past.isEmpty() ? plan.past : words.subList(0, Math.min(1, words.size())));
        }
        addNear(SearchPlan.MAX_SEARCHES);
        for (var set : result.past) {
            for (var time : SearchPlan.getOtherTime(result.times)) {
                queue.add(new Step(set, time, true));
            }
        }
        searchNext();
    }

    private int getPresent() {
        return ConnectionsManager.getInstance(account).getCurrentTime();
    }

    private void addNear(int max) {
        for (var set : sets.subList(0, Math.min(sets.size(), Math.max(1, max / result.times.size())))) {
            if (!result.words.contains(set)) {
                result.words.add(set);
            }
            for (var time : result.times) {
                queue.add(new Step(set, time, false));
            }
        }
    }

    private void searchNext() {
        var step = queue.poll();
        if (step == null) {
            merge();
            return;
        }
        onProgress.accept(LocaleController.formatString(R.string.AiFindPostsFinding, step.words));
        requestToken = PostSearch.request(account, step.words, step.time, FOUND_BY_WORDS, (response, error) -> {
            if (cancelled) {
                return;
            }
            requestToken = 0;
            if (response instanceof TLRPC.messages_Messages found) {
                answered++;
                add(found, step);
            } else if (error != null) {
                FileLog.e("cannot search in the other channels: " + error.text);
                if (PostSearch.isRefused(error)) {
                    result.refused = true;
                    queue.clear();
                }
            }
            searchNext();
        });
    }

    private void add(TLRPC.messages_Messages found, Step step) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(new ArrayList<>(found.users), true);
        controller.putChats(new ArrayList<>(found.chats), true);
        for (var user : found.users) {
            users.put(user.id, user);
        }
        for (var chat : found.chats) {
            chats.put(chat.id, chat);
        }
        for (var message : found.messages) {
            long dialogId = MessageObject.getDialogId(message);
            String text = UnreadSummaryHelper.getText(message);
            var key = new Key(dialogId, message.id);
            // the chat of the message has been searched already, and a digest tells what others have written
            if (dialogId >= 0 || dialogId == about.dialogId || text.isEmpty() || !step.time.contains(message.date) || DailyDigest.hasPosts(account, dialogId)
                    || dialogId == about.sourceId && message.id == about.sourceMessage) {
                continue;
            }
            var post = (step.past ? old : near).computeIfAbsent(key, k -> new Post(message, dialogId, text));
            post.score++;
            post.precise |= plan.past.contains(step.words);
        }
    }

    /**
     * What goes on now is told by the last hours, if there is something.
     *
     * @return whether it is looked for once more: the last news about it can be older than a week
     */
    private boolean narrow() {
        int present = getPresent();
        var dates = new ArrayList<Integer>();
        for (var post : near.values()) {
            dates.add(post.getDate());
        }
        int length = SearchPlan.getNow(dates, present, 0);
        if (length > 0) {
            result.times = Collections.singletonList(new SearchPlan.Range(present - length, 0));
            near.entrySet().removeIf(post -> {
                boolean before = post.getValue().getDate() < present - length;
                if (before && post.getValue().precise) {
                    old.put(post.getKey(), post.getValue());
                }
                return before;
            });
            return false;
        }
        var around = SearchPlan.getDaysAround(about.date, present, true, TimeZone.getDefault());
        if (result.refused || around.get(0).after() >= present - NOW_SECONDS) {
            return false;
        }
        result.times = around;
        addNear(SearchPlan.MAX_SEARCHES / 2);
        return !queue.isEmpty();
    }

    private void merge() {
        if (plan.now && !widened) {
            widened = true;
            if (narrow()) {
                searchNext();
                return;
            }
        }
        old.keySet().removeAll(near.keySet());
        if (answered == 0 && !result.words.isEmpty()) {
            result.error = LocaleController.getString(result.refused ? R.string.AiFindPostsWait : R.string.AiAskChannelsFailed);
        }
        if (near.isEmpty() && old.isEmpty()) {
            onFound.accept(result);
            return;
        }
        var first = new ArrayList<>(near.values());
        // the others tell the same news at the same time
        boolean newest = plan.latest || plan.getTime() != null;
        ToIntFunction<Post> distance = post -> newest ? -post.getDate() : Math.abs(post.getDate() - about.date);
        Collections.sort(first, (a, b) -> a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(distance.applyAsInt(a), distance.applyAsInt(b)));
        var shared = new ArrayList<>(SearchPlan.share(first, Post::getDate, result.times).subList(0, Math.min(MAX_COMPARED, first.size())));
        var past = new ArrayList<>(old.values());
        Collections.sort(past, (a, b) -> Integer.compare(b.score, a.score));
        var second = SearchPlan.acrossTime(past, Post::getDate, MAX_COMPARED);
        Utilities.globalQueue.postRunnable(() -> {
            var news = group(shared, false);
            var story = group(second, true);
            AndroidUtilities.runOnUIThread(() -> {
                if (!cancelled) {
                    judge(news, story);
                }
            });
        });
    }

    /**
     * One of those that are the same, without the copies of the message itself. The same news with other numbers is newer.
     *
     * @param byCopies what many have written matters more
     */
    private List<Post> group(List<Post> posts, boolean byCopies) {
        var texts = new ArrayList<String>();
        texts.add(about.text);
        for (var post : posts) {
            texts.add(post.text);
        }
        var groups = TextCopies.group(texts);
        var firsts = new ArrayList<Post>();
        var copies = groups.remove(0);
        if (copies.size() > 1) {
            var last = getLast(posts, copies.subList(1, copies.size()));
            if (last.getDate() > about.date && TextCopies.hasOtherNumbers(about.text, last.text)) {
                firsts.add(last);
            }
        }
        if (byCopies) {
            Collections.sort(groups, (a, b) -> a.size() != b.size() ? Integer.compare(b.size(), a.size()) : Integer.compare(posts.get(b.get(0) - 1).score, posts.get(a.get(0) - 1).score));
        }
        for (var group : groups) {
            Post first = null;
            for (int index : group) {
                var post = posts.get(index - 1);
                // most likely the source
                first = first == null || post.getDate() < first.getDate() ? post : first;
            }
            firsts.add(first);
            var last = getLast(posts, group);
            if (!byCopies && TextCopies.hasOtherNumbers(first.text, last.text)) {
                firsts.add(last);
            }
        }
        return firsts;
    }

    /** @param group places in the list, from one */
    private static Post getLast(List<Post> posts, List<Integer> group) {
        Post last = null;
        for (int index : group) {
            var post = posts.get(index - 1);
            last = last == null || post.getDate() > last.getDate() ? post : last;
        }
        return last;
    }

    /** Fast decisions leave out what the words have found by chance: among old posts nearly everything can be. */
    private void judge(List<Post> news, List<Post> past) {
        if (news.isEmpty() && past.isEmpty() || !Decisions.isAllowed(target, about.dialogId)) {
            deliver(news, past);
            return;
        }
        var judgedPast = SearchPlan.acrossTime(past, Post::getDate, Decisions.getMaxItems() / 3);
        var judged = new ArrayList<>(news.subList(0, Math.min(news.size(), Decisions.getMaxItems() - judgedPast.size())));
        int count = judged.size();
        judged.addAll(judgedPast);
        String asked = DecisionPrompts.useful(question, String.join(", ", result.words), true, !about.selected.isEmpty());
        var items = new ArrayList<Decisions.Item>();
        for (var post : judged) {
            var chat = chats.get(-post.dialogId);
            items.add(new Decisions.Item(asked, DecisionPrompts.found(chat == null || chat.title == null ? "" : chat.title, LocaleController.formatDateAudio(post.getDate(), true), post.text, about.text, about.selected)));
        }
        onProgress.accept(LocaleController.getString(R.string.AiDecisionsChoosing));
        aiTask = Decisions.ask(items, (probabilities, error) -> {
            aiTask = null;
            if (probabilities == null) {
                deliver(news, past);
                return;
            }
            var usefulNews = new ArrayList<Post>();
            for (int i : DecisionPrompts.pick(Arrays.copyOf(probabilities, count), news.size(), news.size())) {
                usefulNews.add(news.get(i));
            }
            var same = new ArrayList<Integer>();
            for (int i = count; i < judged.size(); i++) {
                if (DecisionPrompts.isSame(probabilities[i])) {
                    same.add(i);
                }
            }
            Collections.sort(same, (a, b) -> Double.compare(DecisionPrompts.get(probabilities, b), DecisionPrompts.get(probabilities, a)));
            var usefulPast = new ArrayList<Post>();
            for (int i : same) {
                usefulPast.add(judged.get(i));
            }
            deliver(SearchPlan.share(usefulNews, Post::getDate, result.times), usefulPast);
        });
    }

    private void deliver(List<Post> news, List<Post> past) {
        int max = target.isDevice ? MAX_POSTS_DEVICE : SummaryPrompt.VOLUME_POSTS_ABOUT[NekoConfig.aiSummaryVolume];
        var chosenPast = SearchPlan.acrossTime(past, Post::getDate, max / 3);
        var chosen = new ArrayDeque<>(news.subList(0, Math.min(news.size(), max - chosenPast.size())));
        // the last ones are left out if there is no room for all of them
        for (var post : chosenPast) {
            for (int i = 0; i < 2 && !chosen.isEmpty(); i++) {
                result.messages.add(chosen.poll().message);
            }
            result.messages.add(post.message);
        }
        for (var post : chosen) {
            result.messages.add(post.message);
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        onFound.accept(result);
    }
}

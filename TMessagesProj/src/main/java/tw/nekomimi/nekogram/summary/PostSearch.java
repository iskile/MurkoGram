package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TimeZone;
import java.util.function.Predicate;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Finds posts in all the channels of the user: a model turns the question into several sets of keywords, Telegram
 * searches for each of them, and the results are put together without repeats. UI thread.
 */
final class PostSearch implements MessageSearch {

    /** A post, and the channels that have the same one. */
    static final class Post {
        final long dialogId;
        final int id;
        final int date;
        final String text;
        final List<Long> others = new ArrayList<>();

        Post(long dialogId, int id, int date, String text) {
            this.dialogId = dialogId;
            this.id = id;
            this.date = date;
            this.text = text;
        }
    }

    private record Key(long dialogId, int id) {
    }

    private record Step(String words, SearchPlan.Range time) {
    }

    private static final class Found {
        final TLRPC.Message message;
        final long dialogId;
        final String text;
        int score;

        Found(TLRPC.Message message, long dialogId, String text) {
            this.message = message;
            this.dialogId = dialogId;
            this.text = text;
        }
    }

    private static final int MAX_ROUNDS = 2;
    private static final int FOUND_BY_WORDS = 40;
    // of the ones that are compared with each other
    private static final int MAX_FOUND = 200;
    private static final int LINE_TOKENS = 25;
    // what is new is not older, if there is something
    private static final int NEW_SECONDS = 7 * 24 * 60 * 60;
    private static final int MAX_SHOWN_CHARS = 400;
    // a digest tells about all of them, an answer needs only the best ones
    private static final int DIGEST_FOUND_BY_WORDS = 100;
    private static final int DIGEST_POSTS = 150;

    private final int account;
    private final AiClient.Target target;
    private final String question;
    private final String earlier;
    private final Listener listener;
    private int maxPosts;
    private int foundByWords = FOUND_BY_WORDS;
    private boolean digest;
    private boolean anyTime;
    // the time that the user has chosen, 0 without a limit
    private final int from;
    private final int to;
    private Predicate<TLRPC.Message> wanted = message -> true;

    // of this round
    private final LinkedHashMap<Key, Found> found = new LinkedHashMap<>();
    // found before the time of "now", the next round goes further back
    private final LinkedHashMap<Key, Found> older = new LinkedHashMap<>();
    private final HashSet<Key> given = new HashSet<>();
    private final LinkedHashMap<Long, TLRPC.User> users = new LinkedHashMap<>();
    private final HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
    private final LinkedHashSet<String> words = new LinkedHashSet<>();
    private final ArrayDeque<Step> queue = new ArrayDeque<>();
    // of all the rounds, for the list
    private final ArrayList<Post> posts = new ArrayList<>();
    private final HashSet<Key> listed = new HashSet<>();
    private SearchPlan plan;
    // how long "now" was in this round, see SearchPlan.getNow
    private int nowLength;
    private int round;
    private int answered;
    private String lastError;
    private boolean refused;
    private int requestToken;
    private AiClient.Task aiTask;
    private boolean preparing;
    private boolean comparing;
    private boolean cancelled;

    PostSearch(int account, AiClient.Target target, String question, String earlier, int from, int to, Listener listener) {
        this.account = account;
        this.target = target;
        this.question = question;
        this.earlier = earlier;
        this.from = from;
        this.to = to;
        this.listener = listener;
        maxPosts = target.isDevice ? 10 : 40;
    }

    /** @param wanted leaves out the posts that the digest is not about */
    PostSearch forDigest(Predicate<TLRPC.Message> wanted) {
        this.wanted = wanted;
        digest = true;
        if (!target.isDevice) {
            maxPosts = DIGEST_POSTS;
        }
        foundByWords = DIGEST_FOUND_BY_WORDS;
        return this;
    }

    /** The best ones first. */
    List<Post> getPosts() {
        return posts;
    }

    @Override
    public boolean isBusy() {
        return !cancelled && (requestToken != 0 || aiTask != null || preparing || comparing);
    }

    @Override
    public boolean canGoOn() {
        return round < MAX_ROUNDS && !refused;
    }

    @Override
    public boolean isCut() {
        return refused;
    }

    @Override
    public void setRead(List<SummaryPrompt.Entry> entries) {
        for (var entry : entries) {
            given.add(new Key(entry.dialogId, entry.id));
        }
    }

    @Override
    public String describe() {
        return String.join(", ", words);
    }

    @Override
    public void ignoreTime() {
        anyTime = true;
    }

    @Override
    public SearchPlan.Time getTime() {
        return plan == null ? null : plan.getTime();
    }

    @Override
    public SearchPlan.Time getToldTime() {
        return plan == null ? null : plan.getToldTime();
    }

    @Override
    public void release() {
        cancel();
        found.clear();
        older.clear();
        given.clear();
        users.clear();
        chats.clear();
        queue.clear();
    }

    @Override
    public void cancel() {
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

    @Override
    public void find() {
        round++;
        found.clear();
        queue.clear();
        answered = 0;
        lastError = null;
        listener.onProgress(LocaleController.getString(R.string.AiAskPlanning));
        preparing = true;
        ChannelLanguages.getNames(account, languages -> {
            preparing = false;
            if (!cancelled) {
                makePlan(languages);
            }
        });
    }

    private void makePlan(List<String> languages) {
        int maxWords = SearchPlan.getMaxWords(target.isDevice, languages.size());
        long now = ConnectionsManager.getInstance(account).getCurrentTime();
        aiTask = AiClient.complete(target, SearchPlan.systemForPosts(maxWords, languages, false), SearchPlan.userForPosts(now, TimeZone.getDefault(), earlier, question, words), (answer, error) -> {
            if (cancelled) {
                return;
            }
            aiTask = null;
            // the content filter of AICore can stop this too: then the words of the question are looked for
            if (error != null && !(error instanceof AiCoreClient.BlockedException)) {
                listener.onFailed(error, error.getLocalizedMessage());
                return;
            }
            var last = plan;
            plan = SearchPlan.parse(answer == null ? "" : answer.getText(), question, Collections.emptyList(), words, TimeZone.getDefault());
            if (last != null) {
                plan.takeTime(last);
            } else {
                if (anyTime) {
                    plan.ignoreTime();
                }
                plan.limit(from, to, (int) now, TimeZone.getDefault());
            }
            if (plan.words.isEmpty() && words.isEmpty()) {
                plan.addWordsOf(question);
            }
            for (var set : plan.words.subList(0, Math.min(plan.words.size(), plan.getMaxWords(maxWords)))) {
                words.add(set);
                for (var time : plan.getTimes()) {
                    queue.add(new Step(set, time));
                }
            }
            searchNext();
        });
    }

    private int getPresent() {
        return ConnectionsManager.getInstance(account).getCurrentTime();
    }

    private void searchNext() {
        var step = queue.poll();
        if (step == null) {
            narrow();
            merge();
            return;
        }
        listener.onProgress(LocaleController.formatString(R.string.AiFindPostsFinding, step.words));
        requestToken = request(account, step.words, step.time, foundByWords, (response, error) -> {
            if (cancelled) {
                return;
            }
            requestToken = 0;
            if (response instanceof TLRPC.messages_Messages result) {
                answered++;
                add(result);
            } else if (error != null) {
                FileLog.e("cannot search in the channels: " + error.text);
                lastError = LocaleController.getString(isRefused(error) ? R.string.AiFindPostsWait : R.string.FindOriginalFailed);
                if (isRefused(error)) {
                    // what is found already is better than minutes of waiting
                    refused = true;
                    queue.clear();
                }
            }
            searchNext();
        });
    }

    /** One search in all the channels, the newest posts first. Telegram never makes it wait: too many of them fail at once. */
    static int request(int account, String words, SearchPlan.Range time, int limit, RequestDelegate callback) {
        var request = new TLRPC.TL_messages_searchGlobal();
        request.broadcasts_only = true;
        request.q = words;
        request.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        request.min_date = time.after();
        request.max_date = time.before();
        request.offset_peer = new TLRPC.TL_inputPeerEmpty();
        request.limit = limit;
        return ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> callback.run(response, error)), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
    }

    /** There have been too many searches: the next ones would fail too. */
    static boolean isRefused(TLRPC.TL_error error) {
        return error.code == 420 || error.text != null && error.text.startsWith("FLOOD_");
    }

    private void add(TLRPC.messages_Messages result) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(new ArrayList<>(result.users), true);
        controller.putChats(new ArrayList<>(result.chats), true);
        for (var user : result.users) {
            users.put(user.id, user);
        }
        for (var chat : result.chats) {
            chats.put(chat.id, chat);
        }
        for (var message : result.messages) {
            long dialogId = MessageObject.getDialogId(message);
            String text = UnreadSummaryHelper.getText(message);
            var key = new Key(dialogId, message.id);
            if (dialogId < 0 && !text.isEmpty() && !given.contains(key) && plan.contains(message.date) && wanted.test(message)) {
                found.computeIfAbsent(key, k -> new Found(message, dialogId, text)).score++;
            }
        }
    }

    /** What goes on now is told by the last hours. */
    private void narrow() {
        if (!plan.now) {
            return;
        }
        for (var post : older.entrySet()) {
            found.putIfAbsent(post.getKey(), post.getValue());
        }
        older.clear();
        var dates = new ArrayList<Integer>();
        for (var post : found.values()) {
            dates.add(post.message.date);
        }
        nowLength = SearchPlan.getNow(dates, getPresent(), nowLength);
        plan.narrow(nowLength, getPresent());
        found.entrySet().removeIf(post -> {
            boolean before = !plan.contains(post.getValue().message.date);
            if (before) {
                older.put(post.getKey(), post.getValue());
            }
            return before;
        });
    }

    /** The posts that the most searches have found, one of those that are the same. */
    private void merge() {
        if (found.isEmpty()) {
            if (lastError != null && (answered == 0 || refused)) {
                listener.onFailed(null, lastError);
            } else if (canGoOn()) {
                find();
            } else {
                listener.onFound(new TLRPC.TL_messages_messages(), Collections.emptyMap());
            }
            return;
        }
        var sorted = new ArrayList<>(found.values());
        int newest = getNewest();
        Collections.sort(sorted, (a, b) -> {
            boolean isNew = a.message.date >= newest;
            if (isNew != b.message.date >= newest) {
                return isNew ? -1 : 1;
            }
            if (isAboutNow() && a.message.date != b.message.date) {
                return Integer.compare(b.message.date, a.message.date);
            }
            return a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(b.message.date, a.message.date);
        });
        var compared = new ArrayList<>(SearchPlan.share(sorted, post -> post.message.date, plan.getTimes()).subList(0, Math.min(MAX_FOUND, sorted.size())));
        var texts = new ArrayList<String>();
        for (var post : compared) {
            texts.add(post.text);
        }
        comparing = true;
        Utilities.globalQueue.postRunnable(() -> {
            var groups = TextCopies.group(texts);
            AndroidUtilities.runOnUIThread(() -> {
                if (!cancelled) {
                    comparing = false;
                    judge(compared, groups);
                }
            });
        });
    }

    /** Fast decisions leave out what the words have found by chance. Without them the number of the searches decides. */
    private void judge(List<Found> compared, List<List<Integer>> groups) {
        // a digest tells about all that is found
        if (digest || groups.size() <= DecisionPrompts.MIN_KEPT || !Decisions.isAllowed(target, 0)) {
            deliver(compared, groups, groups.size());
            return;
        }
        String asked = DecisionPrompts.useful(question, describe(), false, false);
        var items = new ArrayList<Decisions.Item>();
        for (var group : groups.subList(0, Math.min(groups.size(), Decisions.getMaxItems()))) {
            var post = compared.get(group.get(0));
            var chat = chats.get(-post.dialogId);
            items.add(new Decisions.Item(asked, DecisionPrompts.found(chat == null || chat.title == null ? "" : chat.title, LocaleController.formatDateAudio(post.message.date, true), post.text, null, "")));
        }
        listener.onProgress(LocaleController.getString(R.string.AiDecisionsChoosing));
        aiTask = Decisions.ask(items, (probabilities, error) -> {
            aiTask = null;
            if (probabilities == null) {
                deliver(compared, groups, groups.size());
                return;
            }
            // all that nobody has said anything against is in the list
            var sorted = new ArrayList<List<Integer>>();
            for (int i : DecisionPrompts.pick(probabilities, items.size(), items.size())) {
                sorted.add(groups.get(i));
            }
            int newest = getNewest();
            Collections.sort(sorted, (a, b) -> {
                int first = compared.get(a.get(0)).message.date;
                int second = compared.get(b.get(0)).message.date;
                return isAboutNow() ? Integer.compare(second, first) : Boolean.compare(second >= newest, first >= newest);
            });
            // of those that have not been judged the model reads as many as without the decisions
            int readable = sorted.size() + Math.max(0, Math.min(groups.size(), maxPosts) - items.size());
            var shared = new ArrayList<>(SearchPlan.share(sorted, group -> compared.get(group.get(0)).message.date, plan.getTimes()));
            shared.addAll(groups.subList(items.size(), groups.size()));
            deliver(compared, shared, readable);
        });
    }

    /** What is new is not older; 0 if the question is not about it, "the last Fridays" are not only the last one. */
    private int getNewest() {
        return plan.latest && plan.getTimes().size() == 1 ? getPresent() - NEW_SECONDS : 0;
    }

    /** Then only the time decides what goes first. */
    private boolean isAboutNow() {
        return plan.now && !digest;
    }

    /** @param readable that many of the first ones may be given to the model */
    private void deliver(List<Found> compared, List<List<Integer>> groups, int readable) {
        var result = new TLRPC.TL_messages_messages();
        int maxChars = (int) (SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume] * 0.8);
        int maxTokens = target.getMaxPromptTokens() == 0 ? Integer.MAX_VALUE : (int) (target.getMaxPromptTokens() * 0.6);
        int chars = 0;
        int tokens = 0;
        int number = 0;
        for (var group : groups) {
            boolean canRead = number++ < readable;
            // the first of them all is most likely the source
            Found first = null;
            Found last = null;
            for (int index : group) {
                var post = compared.get(index);
                if (first == null || post.message.date < first.message.date) {
                    first = post;
                }
                if (last == null || post.message.date > last.message.date) {
                    last = post;
                }
            }
            var post = new Post(first.dialogId, first.message.id, first.message.date, first.text.length() > MAX_SHOWN_CHARS ? first.text.substring(0, MAX_SHOWN_CHARS) : first.text);
            for (int index : group) {
                long other = compared.get(index).dialogId;
                if (other != first.dialogId && !post.others.contains(other)) {
                    post.others.add(other);
                }
            }
            if (listed.add(new Key(post.dialogId, post.id))) {
                posts.add(post);
            }
            String read = first.text.substring(0, Math.min(first.text.length(), SummaryPrompt.MAX_MESSAGE_CHARS));
            chars += read.length();
            tokens += SummaryPrompt.estimateTokens(read) + LINE_TOKENS;
            if (result.messages.isEmpty() || canRead && result.messages.size() < maxPosts && chars < maxChars && tokens < maxTokens) {
                result.messages.add(first.message);
                if (TextCopies.hasOtherNumbers(first.text, last.text)) {
                    // the same news with other numbers is newer
                    result.messages.add(last.message);
                    chars += Math.min(last.text.length(), SummaryPrompt.MAX_MESSAGE_CHARS);
                    tokens += SummaryPrompt.estimateTokens(last.text) + LINE_TOKENS;
                }
            }
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        listener.onFound(result, Collections.emptyMap());
    }
}

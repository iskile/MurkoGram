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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TimeZone;
import java.util.function.Function;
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

    private static final class Found {
        final TLRPC.Message message;
        final long dialogId;
        final String text;
        // how many searches have found it: with the words of the model, and with fewer of them
        int score;
        int fewer;

        Found(TLRPC.Message message, long dialogId, String text) {
            this.message = message;
            this.dialogId = dialogId;
            this.text = text;
        }

        Key getKey() {
            return new Key(dialogId, message.id);
        }

        Post toPost() {
            return new Post(dialogId, message.id, message.date, text.length() > MAX_SHOWN_CHARS ? text.substring(0, MAX_SHOWN_CHARS) : text);
        }
    }

    private static final int MAX_ROUNDS = 2;
    // Telegram gives no more at once
    private static final int FOUND_BY_WORDS = 100;
    private static final int DEVICE_POSTS = 10;
    // the posts of every channel are a chat of their own, and a small model gets only a few chats at once
    private static final int DEVICE_CHANNELS = 16;
    // with each other, the rest is only for the list
    private static final int MAX_COMPARED = 2000;
    private static final int LINE_TOKENS = 25;
    // what is new is not older, if there is something
    private static final int DAY = 24 * 60 * 60;
    private static final int NEW_SECONDS = 7 * DAY;
    private static final int MAX_SHOWN_CHARS = 400;
    // no more searches with fewer words then: without a time they find the posts of years about anything
    private static final int ENOUGH = 10;
    // with fewer posts than this single words are looked for too
    private static final int FEW = 5;
    private static final int MAX_MAIN_WORDS = 3;
    private static final int SHORT_NOW = 3 * 60 * 60;
    private static final double GROUPS_PART = 0.35;

    private final int account;
    private final AiClient.Target target;
    private final String question;
    private final String earlier;
    private final Listener listener;
    // in one request to the model
    private int maxPosts;
    // that many requests can read the posts, see GroupReader
    private int requests;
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
    private final ArrayDeque<TimeParts.Step> queue = new ArrayDeque<>();
    private final FewerWords fewer = new FewerWords();
    // the ones that it has given: what only they have found goes last and says nothing about the time
    private final HashSet<String> fewerWords = new HashSet<>();
    // the searches of this round that have not given all
    private final ArrayList<TimeParts.Cut> cuts = new ArrayList<>();
    // of the time, they share the places; the oldest first, null while it is one
    private List<SearchPlan.Range> parts;
    // when the parts were searched too, 0 if they were not
    private int splitRound;
    private TimeParts.Beginning beginning;
    private TimeParts.Step earlierStep;
    // of all the rounds, for the count
    private final HashSet<Key> known = new HashSet<>();
    // with the post that is read instead
    private final HashMap<Key, Key> copies = new HashMap<>();
    private boolean more;
    private boolean counted;
    // of all the rounds, for the list
    private final ArrayList<Post> posts = new ArrayList<>();
    private final HashSet<Key> listed = new HashSet<>();
    private SearchPlan plan;
    // how long "now" was in this round, see SearchPlan.getNow
    private int nowLength;
    private NewestPosts newest;
    // when they were read, 0 if they were not
    private int newestRound;
    private int mainWordsRound;
    // who reads the groups, null if they are not searched
    private AiClient.Target groupTarget;
    private GroupSearch groupSearch;
    private final LinkedHashSet<String> groupWords = new LinkedHashSet<>();
    private boolean groupsRefused;
    private int round;
    private int answered;
    private String lastError;
    private boolean refused;
    // while fewer words were searched for
    private boolean fewerRefused;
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
        maxPosts = target.isDevice ? DEVICE_POSTS : SummaryPrompt.VOLUME_POSTS[NekoConfig.aiSummaryVolume];
        requests = GroupReader.getMax(target);
    }

    /**
     * @param requests to the model, see {@link GroupReader#getMax}
     * @param wanted   leaves out the posts that the digest is not about
     */
    PostSearch forDigest(int requests, Predicate<TLRPC.Message> wanted) {
        this.requests = requests;
        this.wanted = wanted;
        digest = true;
        if (!target.isDevice) {
            // a digest tells about all of them, an answer needs only the best ones
            maxPosts = SummaryPrompt.VOLUME_DIGEST_POSTS[NekoConfig.aiSummaryVolume];
        }
        return this;
    }

    /**
     * The groups of the user are searched too, see {@link GroupSearch}.
     *
     * @param target who reads them: what people write there goes only to the model that is chosen for groups
     */
    PostSearch withGroups(AiClient.Target target) {
        groupTarget = target;
        return this;
    }

    /** What has been looked for in the groups, null if they have not been searched. */
    String describeGroups() {
        return groupWords.isEmpty() ? null : String.join(", ", groupWords);
    }

    /** The groups would be searched, but the question names nothing to look for. */
    boolean isWithoutGroups() {
        return groupTarget != null && groupWords.isEmpty() && plan != null && plan.everything;
    }

    /** The best ones first, or the newest ones if the time has parts. */
    List<Post> getPosts() {
        if (parts == null) {
            return posts;
        }
        // the order of the places in the prompt goes from one part of the time to another
        var sorted = new ArrayList<>(posts);
        Collections.sort(sorted, (a, b) -> Integer.compare(b.date, a.date));
        return sorted;
    }

    @Override
    public boolean isBusy() {
        return !cancelled && (requestToken != 0 || aiTask != null || newest != null || groupSearch != null || preparing || comparing);
    }

    @Override
    public boolean canGoOn() {
        return round < MAX_ROUNDS && !refused;
    }

    @Override
    public boolean isCut() {
        return refused || groupsRefused;
    }

    @Override
    public Count getCount() {
        if (!counted) {
            return null;
        }
        int count = 0;
        for (var key : known) {
            count += copies.containsKey(key) ? 0 : 1;
        }
        return new Count(count, more);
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
        if (newest != null) {
            newest.cancel();
            newest = null;
        }
        if (groupSearch != null) {
            groupSearch.cancel();
            groupSearch = null;
        }
    }

    @Override
    public void find() {
        round++;
        found.clear();
        queue.clear();
        cuts.clear();
        answered = 0;
        lastError = null;
        fewerRefused = false;
        String pause = getPauseText(account);
        if (pause != null) {
            // the words would cost a request to the model, and nobody could look for them
            listener.onFailed(null, pause);
            return;
        }
        if (plan != null && plan.everything) {
            // no words have been tried, so the model would only be asked the same once more
            plan.limitAgain(NEW_SECONDS, getPresent());
            // they are of the last day only
            parts = null;
            searchNext();
            return;
        }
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
        // what the pairs have found has not all been read, so the model may name them
        var tried = getNamed();
        long now = ConnectionsManager.getInstance(account).getCurrentTime();
        aiTask = AiClient.complete(target.forHelp(), SearchPlan.systemForPosts(maxWords, languages, false, groupTarget != null), SearchPlan.userForPosts(now, TimeZone.getDefault(), digest ? "" : NekoConfig.aiTown, earlier, question, tried, groupWords), (answer, error) -> {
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
            plan = SearchPlan.parse(answer == null ? "" : answer.getText(), question, Collections.emptyList(), tried, TimeZone.getDefault());
            if (last != null) {
                plan.takeTime(last);
            } else {
                if (anyTime) {
                    plan.ignoreTime();
                }
                plan.limit(from, to, (int) now, TimeZone.getDefault());
            }
            if (plan.everything) {
                // some of them can be there, if it has not understood what the question is about
                plan.words.clear();
                plan.limitTo(DAY, (int) now);
            } else if (plan.words.isEmpty() && words.isEmpty()) {
                plan.addWordsOf(question);
            }
            for (var set : plan.words.subList(0, Math.min(plan.words.size(), plan.getMaxWords(maxWords)))) {
                words.add(set);
                // a pair of the last round that was not needed then
                fewerWords.remove(set);
                for (var time : plan.getTimes()) {
                    queue.add(new TimeParts.Step(set, time));
                }
            }
            searchNext();
        });
    }

    /** The words of the model in all the rounds. */
    private List<String> getNamed() {
        var named = new ArrayList<>(words);
        named.removeAll(fewerWords);
        return named;
    }

    private int getPresent() {
        return ConnectionsManager.getInstance(account).getCurrentTime();
    }

    private void searchNext() {
        var step = queue.poll();
        if (step != null && fewerWords.contains(step.words())) {
            if (hasEnough()) {
                queue.clear();
                step = null;
            } else {
                words.add(step.words());
            }
        }
        if (step == null) {
            if (goFurther() || addFewerWords() || addMainWords()) {
                searchNext();
            } else if (needsNewest()) {
                readNewest();
            } else {
                narrow();
                merge();
            }
            return;
        }
        search(step);
    }

    /**
     * What goes on at this moment can be called in another way than the model thinks: then the posts of the last hours
     * are read too, in the places that are left.
     */
    private boolean needsNewest() {
        return newestRound != round && (plan.everything || newestRound == 0 && plan.now && !digest && getFound(true).size() < maxPosts);
    }

    private void readNewest() {
        newestRound = round;
        int present = getPresent();
        int since = plan.everything ? present - (round == 1 ? DAY : NEW_SECONDS) : present - SHORT_NOW;
        var times = plan.now ? Collections.singletonList(new SearchPlan.Range(Math.max(since, plan.getTimes().get(0).after()), 0)) : plan.getTimes();
        listener.onProgress(LocaleController.getString(R.string.AiFindPostsNewest));
        newest = new NewestPosts(account, times, new NewestPosts.Listener() {
            @Override
            public void onPosts(TLRPC.messages_Messages posts, int channel, int channels) {
                answered++;
                listener.onProgress(LocaleController.formatString(R.string.AiFindPostsNewestOf, channel, channels));
                add(posts, plan.everything);
            }

            @Override
            public void onEnd(boolean isMore, boolean isRefused) {
                newest = null;
                if (plan.everything) {
                    more |= isMore;
                    refused |= isRefused;
                    if (isRefused) {
                        lastError = LocaleController.getString(R.string.AiFindPostsWait);
                    }
                }
                searchNext();
            }
        });
        newest.load();
    }

    private void search(TimeParts.Step step) {
        listener.onProgress(LocaleController.formatString(R.string.AiFindPostsFinding, splitRound != round ? step.words() : step.words() + ", " + PeriodPicker.describe(Collections.singletonList(step.time()))));
        requestToken = request(account, step.words(), step.time(), FOUND_BY_WORDS, (response, error) -> {
            if (cancelled) {
                return;
            }
            requestToken = 0;
            if (response instanceof TLRPC.messages_Messages result) {
                answered++;
                boolean own = !fewerWords.contains(step.words());
                int posts = add(result, own);
                // two usual words say nothing about how much there is, and a part of the time nothing about the words
                if (own && splitRound != round) {
                    fewer.add(step.words(), posts);
                }
                if (own) {
                    addCut(step, result);
                }
            } else if (error != null && fewerWords.contains(step.words())) {
                FileLog.e("cannot search in the channels with fewer words: " + error.text);
                if (isRefused(error)) {
                    // the words of the model have been looked for
                    fewerRefused = true;
                    queue.clear();
                }
            } else if (error != null) {
                FileLog.e("cannot search in the channels: " + error.text);
                more = true;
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

    /** Whether Telegram has more of it: it gives the newest ones. */
    private void addCut(TimeParts.Step step, TLRPC.messages_Messages result) {
        int oldest = 0;
        for (var message : result.messages) {
            oldest = oldest == 0 || message.date > 0 && message.date < oldest ? message.date : oldest;
        }
        boolean cut = oldest > 0 && result instanceof TLRPC.TL_messages_messagesSlice && result.count > result.messages.size();
        if (cut) {
            cuts.add(new TimeParts.Cut(step.words(), step.time(), oldest));
        }
        if (splitRound == round) {
            beginning.add(step, cut, result.messages.size(), oldest);
            if (step == earlierStep && oldest > 0) {
                TimeParts.divide(parts, step.time().before());
            }
        }
    }

    /**
     * The searches with a word too many are made once more without it.
     *
     * @return whether there are any
     */
    private boolean addFewerWords() {
        // a digest that has found nothing looks for the words of the next round at first
        if (refused || splitRound == round || hasEnough() || digest && found.isEmpty() && canGoOn()) {
            return false;
        }
        for (var set : fewer.take(SearchPlan.MAX_SEARCHES / plan.getTimes().size(), words)) {
            fewerWords.add(set);
            for (var time : plan.getTimes()) {
                queue.add(new TimeParts.Step(set, time));
            }
        }
        return !queue.isEmpty();
    }

    /**
     * Still next to nothing: the main words, each alone.
     *
     * @return whether there are any
     */
    private boolean addMainWords() {
        if (refused || fewerRefused || digest || plan.everything || splitRound == round || mainWordsRound == round || found.size() >= FEW) {
            return false;
        }
        mainWordsRound = round;
        for (var word : FewerWords.getMain(getNamed(), words, Math.min(MAX_MAIN_WORDS, SearchPlan.MAX_SEARCHES / plan.getTimes().size()))) {
            fewerWords.add(word);
            for (var time : plan.getTimes()) {
                queue.add(new TimeParts.Step(word, time));
            }
        }
        return !queue.isEmpty();
    }

    /** Whether nothing more is looked for with fewer words. A digest tells about all that is found, also by chance. */
    private boolean hasEnough() {
        return (digest || !plan.isTimed()) && found.size() >= ENOUGH || getFound(true).size() >= maxPosts;
    }

    /** @param own the ones that the words of the model have found, or those that only fewer words have found */
    private List<Found> getFound(boolean own) {
        var posts = new ArrayList<Found>();
        for (var post : found.values()) {
            if (post.score > 0 == own) {
                posts.add(post);
            }
        }
        return posts;
    }

    /** What is new or goes on now is told by the newest posts, and a digest without a time is about what is new too. */
    private boolean canSplit() {
        var times = plan.getTimes();
        int start = times.size() == 1 ? times.get(0).after() : 0;
        if (plan.now || times.size() == 1 && start == 0 && (digest || plan.latest)) {
            return false;
        }
        // a day more, the last week can have been chosen some time ago
        return digest || getNewest() == 0 || start > getNewest() - DAY;
    }

    /**
     * What goes on for long has more posts than Telegram gives at once: its parts are searched then, and after that how
     * it has begun. Once for a question.
     *
     * @return whether there is something to search for
     */
    private boolean goFurther() {
        if (refused || !canSplit()) {
            return false;
        }
        if (splitRound == 0) {
            var steps = TimeParts.getSteps(cuts, getPresent());
            if (steps.isEmpty()) {
                return false;
            }
            queue.addAll(steps);
            splitRound = round;
            parts = TimeParts.splitCut(plan.getTimes(), cuts, getPresent());
            beginning = new TimeParts.Beginning(plan.getTimes());
            TimeParts.removeSearched(cuts);
            return true;
        }
        if (splitRound != round) {
            return false;
        }
        earlierStep = beginning.next();
        if (earlierStep == null) {
            return false;
        }
        queue.add(earlierStep);
        return true;
    }

    /** One search in all the channels, the newest posts first. Telegram never makes it wait: too many of them fail at once. */
    static int request(int account, String words, SearchPlan.Range time, int limit, RequestDelegate callback) {
        return ConnectionsManager.getInstance(account).sendRequest(createRequest(true, words, time, limit), (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            keep(account, error);
            callback.run(response, error);
        }), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
    }

    /** @param channels or all the groups */
    static TLRPC.TL_messages_searchGlobal createRequest(boolean channels, String words, SearchPlan.Range time, int limit) {
        var request = new TLRPC.TL_messages_searchGlobal();
        request.broadcasts_only = channels;
        request.groups_only = !channels;
        request.q = words;
        request.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        // only what is later than this comes, and posts are often planned for a full hour
        request.min_date = Math.max(0, time.after() - 1);
        request.max_date = time.before();
        request.offset_peer = new TLRPC.TL_inputPeerEmpty();
        request.limit = limit;
        return request;
    }

    /** @param error of a search in all the chats, see {@link SearchPause} */
    static void keep(int account, TLRPC.TL_error error) {
        if (error == null) {
            SearchPause.forget(account);
        } else if (isRefused(error)) {
            SearchPause.remember(account, error.text, ConnectionsManager.getInstance(account).getCurrentTime());
        }
    }

    /** Null if Telegram has not asked to wait with the searches. */
    static String getPauseText(int account) {
        int minutes = SearchPause.getMinutes(account, ConnectionsManager.getInstance(account).getCurrentTime());
        return minutes == 0 ? null : LocaleController.formatPluralString("AiFindPostsWaitMinutes", minutes);
    }

    /** There have been too many searches: the next ones would fail too. */
    static boolean isRefused(TLRPC.TL_error error) {
        return error.code == 420 || error.text != null && error.text.startsWith("FLOOD_");
    }

    /**
     * @param own whether these were words of the model
     * @return how many posts of the channels there were, the ones that have been read before too
     */
    private int add(TLRPC.messages_Messages result, boolean own) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(new ArrayList<>(result.users), true);
        controller.putChats(new ArrayList<>(result.chats), true);
        for (var user : result.users) {
            users.put(user.id, user);
        }
        for (var chat : result.chats) {
            chats.put(chat.id, chat);
        }
        int count = 0;
        for (var message : result.messages) {
            long dialogId = MessageObject.getDialogId(message);
            String text = UnreadSummaryHelper.getText(message);
            var key = new Key(dialogId, message.id);
            if (dialogId < 0 && !text.isEmpty() && plan.contains(message.date) && wanted.test(message)) {
                count++;
                // what may not be copied locks the whole window, and by chance it is not worth it
                if (!given.contains(key) && !given.contains(copies.get(key)) && (own || !message.noforwards && !controller.isPeerNoForwards(dialogId))) {
                    var post = found.computeIfAbsent(key, k -> new Found(message, dialogId, text));
                    if (own) {
                        post.score++;
                    } else {
                        post.fewer++;
                    }
                }
            }
        }
        return count;
    }

    /** What goes on now is told by the last hours. */
    private void narrow() {
        if (!plan.now) {
            return;
        }
        for (var post : older.entrySet()) {
            var again = found.putIfAbsent(post.getKey(), post.getValue());
            if (again != null && again.score == 0) {
                again.score = post.getValue().score;
            }
        }
        older.clear();
        var own = getFound(true);
        var dates = new ArrayList<Integer>();
        for (var post : own.isEmpty() ? getFound(false) : own) {
            dates.add(post.message.date);
        }
        int length = SearchPlan.getNow(dates, getPresent(), nowLength);
        plan.narrow(length, getPresent());
        if (!own.isEmpty()) {
            nowLength = length;
        }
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
        var sorted = getFound(true);
        var fewer = getFound(false);
        int newest = getNewest();
        Comparator<Found> order = (a, b) -> {
            boolean isNew = a.message.date >= newest;
            if (isNew != b.message.date >= newest) {
                return isNew ? -1 : 1;
            }
            if (isAboutNow() && a.message.date != b.message.date) {
                return Integer.compare(b.message.date, a.message.date);
            }
            if (a.score != b.score || a.score == 0 && a.fewer != b.fewer) {
                return a.score != b.score ? Integer.compare(b.score, a.score) : Integer.compare(b.fewer, a.fewer);
            }
            return Integer.compare(b.message.date, a.message.date);
        };
        Collections.sort(sorted, order);
        Collections.sort(fewer, order);
        // the places that are left, the rest is nothing that anybody would look for in the list
        var spread = SearchPlan.share(fewer, post -> post.message.date, plan.getTimes());
        var others = spread.subList(0, Math.min(spread.size(), Math.max(0, maxPosts - sorted.size())));
        var kept = new HashSet<>(others);
        found.values().removeIf(post -> post.score == 0 && !kept.contains(post));
        counted = true;
        for (var post : sorted) {
            // of the others only those that are read, see deliver
            known.add(post.getKey());
        }
        more |= TimeParts.hasMore(cuts, plan.getTimes());
        if (found.isEmpty()) {
            deliver(new TLRPC.TL_messages_messages());
            return;
        }
        boolean fits = countReadable(sorted, post -> post) == sorted.size() && (!canJudge(sorted.size()) || sorted.size() <= Decisions.getMaxItems(target));
        if (parts == null && canSplit() && !fits && plan.getTimes().get(0).after() > 0) {
            // all of it is found, but not all of it can be read or judged
            parts = TimeParts.split(plan.getTimes(), plan.getTimes(), getPresent());
        }
        var compared = new ArrayList<Found>();
        // how many of them are compared with each other
        var sizes = new ArrayList<Integer>();
        var rest = new ArrayList<Found>();
        if (parts == null) {
            var shared = new ArrayList<>(SearchPlan.share(sorted, post -> post.message.date, plan.getTimes()));
            shared.addAll(others);
            compared.addAll(shared.subList(0, Math.min(MAX_COMPARED, shared.size())));
            sizes.add(compared.size());
            rest.addAll(shared.subList(compared.size(), shared.size()));
        } else {
            // in every part on its own: what many channels have written about is found, and the same alert of another day is no copy
            var left = new ArrayList<>(others);
            var sortedParts = TimeParts.sort(sorted, post -> post.message.date, post -> post.score, parts);
            for (int i = 0; i < sortedParts.size(); i++) {
                var part = sortedParts.get(i);
                var time = parts.get(i);
                // what the parts before it have left, but always a share
                int most = Math.max(MAX_COMPARED / sortedParts.size(), MAX_COMPARED - compared.size());
                var first = new ArrayList<>(part.subList(0, Math.min(most, part.size())));
                rest.addAll(part.subList(first.size(), part.size()));
                for (var post : others) {
                    if (time.contains(post.message.date) && left.remove(post)) {
                        first.add(post);
                    }
                }
                compared.addAll(first);
                sizes.add(first.size());
            }
            rest.addAll(left);
        }
        compared.addAll(rest);
        comparing = true;
        Utilities.globalQueue.postRunnable(() -> {
            var copied = new ArrayList<List<Integer>>();
            int start = 0;
            for (int size : sizes) {
                var some = new ArrayList<TextCopies.Post>();
                for (var post : compared.subList(start, start + size)) {
                    some.add(new TextCopies.Post(post.text, post.dialogId, post.message.date));
                }
                for (var group : TextCopies.group(some)) {
                    var indexes = new ArrayList<Integer>();
                    for (int index : group) {
                        indexes.add(start + index);
                    }
                    copied.add(indexes);
                }
                start += size;
            }
            // these stay behind the others
            var last = new ArrayList<List<Integer>>();
            if (parts != null) {
                copied.removeIf(group -> getScore(compared, group) == 0 && last.add(group));
                Collections.sort(last, (a, b) -> Integer.compare(others.indexOf(compared.get(a.get(0))), others.indexOf(compared.get(b.get(0)))));
            }
            if (plan.everything && parts == null) {
                // what several channels have at once matters more than what comes last
                Collections.sort(copied, (a, b) -> Integer.compare(Math.min(3, countChannels(compared, b)), Math.min(3, countChannels(compared, a))));
            }
            var groups = parts == null ? copied : TimeParts.share(copied, group -> getDate(compared, group), group -> countChannels(compared, group) + getScore(compared, group), group -> getScore(compared, group), maxPosts * requests / 3, plan.getTimes(), parts);
            for (int i = start; i < compared.size(); i++) {
                groups.add(Collections.singletonList(i));
            }
            groups.addAll(last);
            AndroidUtilities.runOnUIThread(() -> {
                if (!cancelled) {
                    comparing = false;
                    for (var group : groups) {
                        var first = getFirst(compared, group);
                        var newestCopy = getLast(compared, group);
                        // see deliver
                        boolean isOther = first != newestCopy && TextCopies.hasOtherNumbers(first.text, newestCopy.text);
                        for (int index : group) {
                            var post = compared.get(index);
                            if (post != first && !(isOther && post == newestCopy)) {
                                copies.put(post.getKey(), first.getKey());
                            } else {
                                // found again with other words, and now it is the one that is read
                                copies.remove(post.getKey());
                            }
                        }
                    }
                    judge(compared, groups);
                }
            });
        });
    }

    /** Without what only fewer words have found, if there is anything else: it does not stand for the others. */
    private static List<Found> getOwn(List<Found> compared, List<Integer> group) {
        boolean isFound = getScore(compared, group) > 0;
        var own = new ArrayList<Found>();
        for (int index : group) {
            if (!isFound || compared.get(index).score > 0) {
                own.add(compared.get(index));
            }
        }
        return own;
    }

    /** The first of them all is most likely the source. */
    private static Found getFirst(List<Found> compared, List<Integer> group) {
        Found first = null;
        for (var post : getOwn(compared, group)) {
            if (first == null || post.message.date < first.message.date) {
                first = post;
            }
        }
        return first;
    }

    private static Found getLast(List<Found> compared, List<Integer> group) {
        Found last = null;
        for (var post : getOwn(compared, group)) {
            if (last == null || post.message.date > last.message.date) {
                last = post;
            }
        }
        return last;
    }

    /** How many searches have found it. */
    private static int getScore(List<Found> compared, List<Integer> group) {
        int score = 0;
        for (int index : group) {
            score = Math.max(score, compared.get(index).score);
        }
        return score;
    }

    private static int getDate(List<Found> compared, List<Integer> group) {
        return getFirst(compared, group).message.date;
    }

    private static int countChannels(List<Found> compared, List<Integer> group) {
        var channels = new HashSet<Long>();
        for (var post : getOwn(compared, group)) {
            channels.add(post.dialogId);
        }
        return channels.size();
    }

    /** A digest tells about all that is found. */
    private boolean canJudge(int count) {
        return !digest && !plan.everything && count > DecisionPrompts.MIN_KEPT && Decisions.isAllowed(target, 0);
    }

    /** Fast decisions leave out what the words have found by chance. Without them the number of the searches decides. */
    private void judge(List<Found> compared, List<List<Integer>> groups) {
        if (!canJudge(groups.size())) {
            deliver(compared, groups, groups.size());
            return;
        }
        // two usual words would say that anything with them is looked for
        String asked = DecisionPrompts.useful(question, String.join(", ", getNamed()), false, false);
        var items = new ArrayList<Decisions.Item>();
        for (var group : groups.subList(0, Math.min(groups.size(), Decisions.getMaxItems(target)))) {
            var post = compared.get(group.get(0));
            var chat = chats.get(-post.dialogId);
            items.add(new Decisions.Item(asked, DecisionPrompts.found(chat == null || chat.title == null ? "" : chat.title, LocaleController.formatDateAudio(post.message.date, true), post.text, null, "")));
        }
        listener.onProgress(LocaleController.getString(R.string.AiDecisionsChoosing));
        aiTask = Decisions.ask(target, items, (probabilities, error) -> {
            aiTask = null;
            if (probabilities == null) {
                deliver(compared, groups, groups.size());
                return;
            }
            // all that nobody has said anything against is in the list
            var sorted = new ArrayList<List<Integer>>();
            var others = new ArrayList<List<Integer>>();
            var weights = new HashMap<List<Integer>, Integer>();
            int own = 0;
            while (own < items.size() && getScore(compared, groups.get(own)) > 0) {
                own++;
            }
            for (int i : DecisionPrompts.pick(probabilities, own, items.size(), items.size())) {
                (i < own ? sorted : others).add(groups.get(i));
                weights.put(groups.get(i), (int) Math.round(DecisionPrompts.get(probabilities, i) * 10));
            }
            int newest = getNewest();
            Comparator<List<Integer>> order = (a, b) -> {
                int first = compared.get(a.get(0)).message.date;
                int second = compared.get(b.get(0)).message.date;
                return isAboutNow() ? Integer.compare(second, first) : Boolean.compare(second >= newest, first >= newest);
            };
            Collections.sort(sorted, order);
            Collections.sort(others, order);
            // of those that there was no judge for as many are read as without the decisions
            int kept = sorted.size() + others.size();
            int readable = kept + Math.max(0, countReadable(groups, group -> getFirst(compared, group)) - items.size());
            var shared = new ArrayList<>(parts == null ? SearchPlan.share(sorted, group -> getDate(compared, group), plan.getTimes())
                    : TimeParts.share(sorted, group -> getDate(compared, group), weights::get, weights::get, maxPosts * requests / 3, plan.getTimes(), parts));
            shared.addAll(SearchPlan.share(others, group -> getDate(compared, group), plan.getTimes()));
            shared.addAll(groups.subList(items.size(), groups.size()));
            deliver(compared, shared, readable);
        });
    }

    /** What can be read for one question. */
    private final class Room {
        // the groups need some of it if the same model reads them
        private final double left = groupTarget != null && groupTarget.setup.equals(target.setup) ? 1 - GROUPS_PART : 1;
        private final int maxChars = (int) (SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume] * 0.8 * requests * left);
        private final int maxTokens = target.getMaxPromptTokens() == 0 ? Integer.MAX_VALUE : (int) (target.getMaxPromptTokens() * 0.6 * requests * left);
        private final PostPlaces places = new PostPlaces(maxPosts * requests);
        private final HashSet<Long> channels = new HashSet<>();
        private int chars;
        private int tokens;

        boolean take(Found post) {
            boolean isNew = !channels.contains(post.dialogId);
            // the first one is read however long it is
            boolean isFirst = channels.isEmpty();
            var read = post.text.substring(0, Math.min(post.text.length(), SummaryPrompt.MAX_MESSAGE_CHARS));
            int moreTokens = SummaryPrompt.estimateTokens(read) + LINE_TOKENS;
            if (!isFirst && (chars + read.length() > maxChars || tokens + moreTokens > maxTokens || target.isDevice && isNew && channels.size() >= DEVICE_CHANNELS)
                    || !places.take(post.text)) {
                return false;
            }
            channels.add(post.dialogId);
            chars += read.length();
            tokens += moreTokens;
            return true;
        }
    }

    /** How many of them get in, one after another. */
    private <T> int countReadable(List<T> all, Function<T, Found> post) {
        var room = new Room();
        int count = 0;
        for (var one : all) {
            count += room.take(post.apply(one)) ? 1 : 0;
        }
        return count;
    }

    /** What is new is not older; 0 if the question is not about it, "the last Fridays" are not only the last one. */
    private int getNewest() {
        return plan.latest && plan.getTimes().size() == 1 ? getPresent() - NEW_SECONDS : 0;
    }

    /** Then only the time decides what goes first. */
    private boolean isAboutNow() {
        return plan.now && !digest;
    }

    /** @param readable that many of them may be given to the model */
    private void deliver(List<Found> compared, List<List<Integer>> groups, int readable) {
        var result = new TLRPC.TL_messages_messages();
        int read = 0;
        var room = new Room();
        for (var group : groups) {
            boolean canRead = read < readable || result.messages.isEmpty();
            var first = getFirst(compared, group);
            var last = getLast(compared, group);
            // the same news with other numbers is newer, so it is read and listed too
            boolean isOther = first != last && TextCopies.hasOtherNumbers(first.text, last.text);
            var post = first.toPost();
            for (int index : group) {
                var copy = compared.get(index);
                if (copy.dialogId != first.dialogId && !(isOther && copy == last) && !post.others.contains(copy.dialogId)) {
                    post.others.add(copy.dialogId);
                }
            }
            boolean isRead = canRead && room.take(first);
            if (!isRead && (plan.everything || getScore(compared, group) == 0)) {
                // nothing but the time or fewer words has found it
                continue;
            }
            known.add(first.getKey());
            if (listed.add(first.getKey())) {
                posts.add(post);
            }
            if (isOther) {
                known.add(last.getKey());
                if (listed.add(last.getKey())) {
                    posts.add(last.toPost());
                }
            }
            if (isRead) {
                result.messages.add(first.message);
                read++;
            }
            if (canRead && isOther && room.take(last)) {
                result.messages.add(last.message);
            }
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        deliver(result);
    }

    /** With what the groups know about it. */
    private void deliver(TLRPC.messages_Messages result) {
        boolean isRefused = refused || fewerRefused;
        var words = groupTarget == null || isRefused ? Collections.<String>emptyList() : getGroupWords();
        groupsRefused |= groupTarget != null && isRefused && !plan.everything;
        if (words.isEmpty()) {
            end(result);
            return;
        }
        groupWords.addAll(words);
        boolean same = groupTarget.setup.equals(target.setup);
        int groupRequests = same ? requests : 1;
        int maxChars = (int) (SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume] * 0.8 * groupRequests * (same ? GROUPS_PART : 1));
        int maxTokens = (int) (groupTarget.getMaxPromptTokens() * 0.6 * groupRequests * (same ? GROUPS_PART : 1));
        groupSearch = new GroupSearch(account, groupTarget.isDevice, maxChars, maxTokens, message -> !given.contains(new Key(MessageObject.getDialogId(message), message.id)), new GroupSearch.Listener() {
            @Override
            public void onProgress(String status) {
                listener.onProgress(status);
            }

            @Override
            public void onEnd(TLRPC.messages_Messages messages, boolean isRefused) {
                groupSearch = null;
                groupsRefused |= isRefused;
                result.messages.addAll(messages.messages);
                result.users.addAll(messages.users);
                result.chats.addAll(messages.chats);
                end(result);
            }
        });
        groupSearch.find(words, plan.getGroupTimes());
    }

    private List<String> getGroupWords() {
        if (plan.everything) {
            return Collections.emptyList();
        }
        var some = new ArrayList<>(plan.groups);
        some.removeAll(groupWords);
        // a small model can forget them, or name the same ones again
        return some.isEmpty() ? FewerWords.getMain(getNamed(), groupWords, MAX_MAIN_WORDS) : some;
    }

    private void end(TLRPC.messages_Messages result) {
        // without the fewer words it would most likely not be refused now, so what the round before has given is not lost
        if (result.messages.isEmpty() && lastError != null && (answered == 0 || refused) && (digest || !fewerRefused)) {
            listener.onFailed(null, lastError);
        } else if (result.messages.isEmpty() && canGoOn()) {
            find();
        } else {
            listener.onFound(result, Collections.emptyMap());
        }
    }
}

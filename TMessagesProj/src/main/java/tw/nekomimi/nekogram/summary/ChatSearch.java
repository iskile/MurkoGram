package tw.nekomimi.nekogram.summary;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Consumer;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Finds the messages of a chat that can answer a question: a model tells what to look for, see {@link SearchPlan}, the
 * search of Telegram finds it, and the messages around are loaded too. If the answer is not there, the next round looks
 * for something else. UI thread.
 */
final class ChatSearch implements MessageSearch {

    private static final int MAX_ROUNDS = 2;
    private static final int PAGE = 100;
    private static final int FOUND_BY_WORD = 40;
    private static final int WORDS_WITH_PERSON = 3;
    private static final int AROUND = 8;
    private static final int AT_ONCE = 3;
    private static final int EXAMPLES = 8;
    // of the newest message, when they are only read because of the time
    private static final int LATEST_RANK = 10;
    // of the message that the question is about
    private static final int ABOUT_SCORE = 1000;
    // between two messages: the time, the number, the name
    private static final int LINE_TOKENS = 15;
    // a model on the phone reads less
    private final int maxWords;
    private final int maxHits;
    private final int maxClusters;
    private final int maxLatest;
    // messages of the days that are asked about
    private final int maxPeriod;

    private final int account;
    private final AiClient.Target target;
    private final long dialogId;
    private final long topicId;
    private final String title;
    private final String type;
    private final String selfName;
    private final String question;
    private final String earlier;
    // the time that the user has chosen, 0 without a limit
    private final int from;
    private final int to;
    private final Listener listener;

    private final HashMap<Integer, TLRPC.Message> messages = new HashMap<>();
    private final LinkedHashMap<Long, TLRPC.User> users = new LinkedHashMap<>();
    private final HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
    private final ArrayList<Integer> latest = new ArrayList<>();
    // what the model has read, the next round is about other messages
    private final HashSet<Integer> given = new HashSet<>();
    private final LinkedHashSet<String> words = new LinkedHashSet<>();
    private final LinkedHashMap<Long, String> people = new LinkedHashMap<>();
    // of this round
    private final HashMap<Integer, SearchPlan.Hit> hits = new HashMap<>();
    // found before the time of "now", the next round goes further back
    private final HashMap<Integer, SearchPlan.Hit> older = new HashMap<>();
    // with the ranks
    private final HashMap<Integer, Integer> chosen = new HashMap<>();
    private String aboutText;
    private String aboutPart = "";
    // the best of the hits, null if only the number of the searches tells it
    private List<SearchPlan.Hit> judged;
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private SearchPlan plan;
    // how long "now" was in this round, see SearchPlan.getNow
    private int nowLength;
    private boolean anyTime;
    private int round;
    // of the searches
    private int answered;
    private String lastError;
    // the latest messages are the whole chat
    private boolean complete;
    // several searches at once
    private final Set<Integer> tokens = new HashSet<>();
    private AiClient.Task aiTask;
    private boolean cancelled;
    // the message that the question is about, null if it is about the chat
    private TLRPC.Message about;
    private int aboutChars;
    private String fallback;
    // see SearchPlan.system
    private List<String> channelLanguages = Collections.emptyList();

    ChatSearch(int account, AiClient.Target target, long dialogId, long topicId, String title, String type, String selfName, String question, String earlier, int from, int to, Listener listener) {
        this.account = account;
        this.target = target;
        this.dialogId = dialogId;
        this.topicId = topicId;
        this.title = title;
        this.type = type;
        this.selfName = selfName;
        this.question = question;
        this.earlier = earlier;
        this.from = from;
        this.to = to;
        this.listener = listener;
        maxWords = target.isDevice ? 5 : SearchPlan.MAX_WORDS;
        maxHits = target.isDevice ? 12 : 48;
        maxClusters = target.isDevice ? 4 : 10;
        maxLatest = target.isDevice ? 30 : PAGE;
        maxPeriod = target.isDevice ? 60 : 3 * PAGE;
    }

    /**
     * The question is about one message of the chat: what is written around it is read too, whatever the searches find.
     *
     * @param text     what is said or written in it
     * @param selected the part of it that is asked about, empty for all of it
     * @param words    what to look for if the model names nothing, null for the words of the question
     * @param maxChars of the found messages that the answer can take: a chat that is longer is searched, not given whole
     */
    ChatSearch about(TLRPC.Message message, String text, String selected, String words, int maxChars) {
        about = message;
        aboutText = text;
        aboutPart = selected;
        fallback = words;
        aboutChars = maxChars;
        messages.put(message.id, message);
        return this;
    }

    /** The plan names also what to look for in the other channels. @param languages in English */
    void setChannelLanguages(List<String> languages) {
        channelLanguages = languages;
    }

    /** Null if the chat was short enough to be read as a whole. */
    SearchPlan getPlan() {
        return plan;
    }

    @Override
    public boolean isBusy() {
        return !cancelled && (!tokens.isEmpty() || aiTask != null);
    }

    @Override
    public boolean canGoOn() {
        return round < MAX_ROUNDS && !latest.isEmpty();
    }

    @Override
    public void setRead(List<SummaryPrompt.Entry> entries) {
        for (var entry : entries) {
            given.add(entry.id);
        }
    }

    @Override
    public void release() {
        cancel();
        messages.clear();
        users.clear();
        chats.clear();
        latest.clear();
        given.clear();
        hits.clear();
        older.clear();
        chosen.clear();
        steps.clear();
    }

    @Override
    public void cancel() {
        cancelled = true;
        for (int token : tokens) {
            ConnectionsManager.getInstance(account).cancelRequest(token, true);
        }
        tokens.clear();
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
    }

    @Override
    public void ignoreTime() {
        anyTime = true;
    }

    @Override
    public SearchPlan.Time getTime() {
        // a short chat is read without a plan
        return plan != null ? plan.getTime() : from > 0 || to > 0 ? new SearchPlan.Time(Collections.singletonList(new SearchPlan.Range(from, to)), false) : null;
    }

    @Override
    public SearchPlan.Time getToldTime() {
        return plan == null ? null : plan.getToldTime();
    }

    @Override
    public String describe() {
        var text = new StringBuilder(String.join(", ", words));
        if (!people.isEmpty()) {
            text.append(text.length() == 0 ? "" : " · ").append(String.join(", ", people.values()));
        }
        return text.toString();
    }

    @Override
    public void find() {
        round++;
        hits.clear();
        chosen.clear();
        judged = null;
        steps.clear();
        answered = 0;
        lastError = null;
        if (round == 1) {
            listener.onProgress(LocaleController.getString(R.string.AiAskPlanning));
            request(getHistory(0, to, 0, PAGE), found -> {
                for (var message : new ArrayList<>(found)) {
                    if (isInTime(message)) {
                        latest.add(message.id);
                    } else {
                        // what is older is not needed
                        complete |= message.date < from;
                        found.remove(message);
                    }
                }
                if (complete && (found.isEmpty() ? about != null : fits(found))) {
                    // the model gets the whole chat
                    round = MAX_ROUNDS;
                    if (about == null) {
                        addLatest(latest.size());
                    } else {
                        // if not all of it fits after all, what stands next to the message stays
                        chosen.put(about.id, 0);
                        if (!latest.contains(about.id)) {
                            // the user has chosen another time
                            addLatest(latest.size());
                            request(getHistory(about.id, 0, -AROUND, AROUND * 2), around -> {
                                addAround(around, false);
                                next();
                            });
                            return;
                        }
                        SearchPlan.spread(chosen, latest, false);
                    }
                    deliver();
                } else {
                    makePlan();
                }
            });
        } else {
            makePlan();
        }
    }

    private boolean fits(List<TLRPC.Message> messages) {
        int chars = 0;
        int tokens = 0;
        for (var message : messages) {
            String text = UnreadSummaryHelper.getText(message);
            chars += text.length();
            tokens += SummaryPrompt.estimateTokens(text) + LINE_TOKENS;
        }
        // some room is left for the names and for the earlier questions
        int maxTokens = target.getMaxPromptTokens();
        int maxChars = SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume];
        return chars < (about == null ? maxChars : Math.min(maxChars, aboutChars)) * 0.8 && (maxTokens == 0 || tokens < maxTokens * 0.6);
    }

    private void makePlan() {
        if (latest.isEmpty()) {
            if (lastError != null) {
                listener.onFailed(null, lastError);
            } else {
                // an empty chat
                deliver();
            }
            return;
        }
        listener.onProgress(LocaleController.getString(R.string.AiAskPlanning));
        var names = new LinkedHashSet<String>();
        var examples = new ArrayList<String>();
        for (int id : latest) {
            var message = messages.get(id);
            if (new MessageObject(account, message, false, false).shouldBlockMessage()) {
                continue;
            }
            String text = UnreadSummaryHelper.getText(message);
            if (text.length() > 3 && examples.size() < EXAMPLES) {
                examples.add(text);
            }
            var user = users.get(MessageObject.getFromChatId(message));
            if (user != null && !user.self) {
                names.add(UnreadSummaryHelper.getPersonName(user));
            }
        }
        Collections.reverse(examples);
        long now = ConnectionsManager.getInstance(account).getCurrentTime();
        var system = SearchPlan.system(selfName, maxWords, about != null, channelLanguages);
        var user = SearchPlan.user(title, type, now, TimeZone.getDefault(), names, examples, earlier, question, words);
        aiTask = AiClient.complete(target.forHelp(), system, user, (answer, error) -> {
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
            plan = SearchPlan.parse(answer == null ? "" : answer.getText(), question, fallback == null ? question : fallback, names, words, TimeZone.getDefault());
            if (anyTime) {
                plan.ignoreTime();
            }
            if (last != null) {
                plan.takeTime(last);
            } else {
                plan.limit(from, to, (int) now, TimeZone.getDefault());
            }
            if (about != null && plan.words.isEmpty() && plan.people.isEmpty()) {
                // with nothing to look for, what stands next to the message tells more than the newest messages of the chat
                plan.latest = plan.now = false;
            }
            findPeople();
        });
    }

    /** What goes on now is told by the last hours. @param dates of what there is about it */
    private void narrow(List<Integer> dates) {
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        nowLength = SearchPlan.getNow(dates, now, nowLength);
        plan.narrow(nowLength, now);
    }

    private boolean isAbout(int id) {
        return about != null && about.id == id;
    }

    private void narrowHits() {
        for (var hit : older.values()) {
            hits.putIfAbsent(hit.id(), hit);
        }
        older.clear();
        if (!plan.now) {
            return;
        }
        var dates = new ArrayList<Integer>();
        for (var hit : hits.values()) {
            if (!isAbout(hit.id())) {
                dates.add(hit.date());
            }
        }
        narrow(dates);
        hits.values().removeIf(hit -> {
            boolean before = !plan.contains(hit.date()) && !isAbout(hit.id());
            if (before) {
                older.put(hit.id(), hit);
            }
            return before;
        });
    }

    /** The people of the plan by their names: most of them have written something lately, the others are asked from the server. */
    private void findPeople() {
        for (var name : plan.people) {
            long id = findPerson(name);
            if (id != 0) {
                people.put(id, name);
                continue;
            }
            var chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
            if (!ChatObject.isChannel(chat) || !chat.megagroup) {
                plan.words.add(0, name);
                continue;
            }
            steps.add(() -> {
                var req = new TLRPC.TL_channels_getParticipants();
                req.channel = MessagesController.getInputChannel(chat);
                var filter = new TLRPC.TL_channelParticipantsSearch();
                filter.q = name;
                req.filter = filter;
                req.limit = 10;
                send(req, (response, error) -> {
                    if (response instanceof TLRPC.channels_ChannelParticipants res) {
                        remember(res.users, res.chats);
                    }
                    long found = findPerson(name);
                    if (found != 0) {
                        people.put(found, name);
                    } else {
                        // somebody who is only spoken about
                        plan.words.add(0, name);
                    }
                    next();
                });
            });
        }
        steps.add(() -> {
            addSearches();
            next();
        });
        next();
    }

    private long findPerson(String name) {
        var known = new ArrayList<People.Person>();
        known.add(new People.Person(UserConfig.getInstance(account).getClientUserId(), selfName));
        for (var user : users.values()) {
            if (!user.self) {
                known.add(new People.Person(user.id, UnreadSummaryHelper.getPersonName(user)));
                String username = UserObject.getPublicUsername(user);
                if (!TextUtils.isEmpty(username)) {
                    known.add(new People.Person(user.id, username));
                }
            }
        }
        return People.find(name, known);
    }

    private void next() {
        var step = steps.poll();
        if (step != null) {
            step.run();
        } else {
            deliver();
        }
    }

    /** Steps that do not need each other, a few at once; the next step comes after all of them. */
    private void addTogether(List<Consumer<Runnable>> parts) {
        if (parts.isEmpty()) {
            return;
        }
        steps.add(() -> {
            var waiting = new ArrayDeque<>(parts);
            int[] left = {parts.size()};
            var onDone = new Runnable() {
                @Override
                public void run() {
                    left[0]--;
                    var part = waiting.poll();
                    if (part != null) {
                        part.accept(this);
                    } else if (left[0] == 0) {
                        next();
                    }
                }
            };
            for (int i = Math.min(AT_ONCE, parts.size()); i > 0; i--) {
                waiting.remove().accept(onDone);
            }
        });
    }

    private void addSearches() {
        answered = 0;
        lastError = null;
        var searched = new ArrayList<>(plan.words.subList(0, Math.min(plan.getMaxWords(maxWords), plan.words.size())));
        int withPerson = Math.min(plan.getTimes().size() > 1 ? 1 : WORDS_WITH_PERSON, searched.size());
        words.addAll(searched);
        if (about != null && round == 1) {
            // no search can find it more times, and it is needed whatever the time is
            SearchPlan.count(hits, about.id, about.date, ABOUT_SCORE);
        }
        var searches = new ArrayList<Consumer<Runnable>>();
        for (var word : searched) {
            addSearch(searches, word, 0, 2);
        }
        for (long person : people.keySet()) {
            for (var word : searched.subList(0, withPerson)) {
                addSearch(searches, word, person, 3);
            }
            if (round == 1) {
                addSearch(searches, "", person, 1);
            }
        }
        addTogether(searches);
        if (searched.isEmpty() && people.isEmpty() && older.isEmpty()) {
            if (plan.now) {
                var dates = new ArrayList<Integer>();
                for (int id : latest) {
                    if (!given.contains(id)) {
                        dates.add(messages.get(id).date);
                    }
                }
                narrow(dates);
            }
            for (var time : plan.isTimed() ? plan.getTimes() : Collections.<SearchPlan.Range>emptyList()) {
                steps.add(() -> readPeriod(time, 0, chosen.size() + maxPeriod / plan.getTimes().size()));
            }
        } else {
            steps.add(() -> {
                narrowHits();
                next();
            });
        }
        steps.add(this::judge);
        steps.add(() -> {
            choose();
            next();
        });
    }

    /** Fast decisions leave out what the words have found by chance. Without them the number of the searches decides. */
    private void judge() {
        if (hits.size() <= DecisionPrompts.MIN_KEPT || !Decisions.isAllowed(target, dialogId)) {
            next();
            return;
        }
        var found = SearchPlan.choose(hits.values(), Math.max(maxHits, Decisions.getMaxItems(target)), plan.getTimes());
        // the message itself is needed in any case
        var own = new ArrayList<SearchPlan.Hit>();
        found.removeIf(hit -> isAbout(hit.id()) && own.add(hit));
        String asked = DecisionPrompts.useful(question, describe(), about != null, !aboutPart.isEmpty());
        var items = new ArrayList<Decisions.Item>();
        // the positions of the items: what is said in a voice message can be unknown
        var asks = new ArrayList<Integer>();
        // only the caption is known: it can speak for the recording, but not against it
        var unheard = new HashSet<Integer>();
        for (int i = 0; i < found.size() && i < Decisions.getMaxItems(target); i++) {
            var message = messages.get(found.get(i).id());
            var object = new MessageObject(account, message, false, false);
            boolean isRecording = object.isVoice() || object.isRoundVideo();
            String said = isRecording ? getSaid(object) : "";
            String body = isRecording ? (UnreadSummaryHelper.getText(message) + "\n" + said).trim() : UnreadSummaryHelper.getBody(object);
            // the user has hidden it
            if (object.shouldBlockMessage()) {
                found.remove(i--);
                continue;
            }
            if (body.isEmpty()) {
                continue;
            }
            var user = users.get(MessageObject.getFromChatId(message));
            String author = user == null ? title : UnreadSummaryHelper.getPersonName(user);
            items.add(new Decisions.Item(asked, DecisionPrompts.found(author, LocaleController.formatDateAudio(message.date, true), body, aboutText, aboutPart)));
            asks.add(i);
            if (isRecording && said.isEmpty()) {
                unheard.add(i);
            }
        }
        if (items.isEmpty()) {
            next();
            return;
        }
        int seen = Math.min(found.size(), Decisions.getMaxItems(target));
        listener.onProgress(LocaleController.getString(R.string.AiDecisionsChoosing));
        aiTask = Decisions.ask(target, items, (probabilities, error) -> {
            aiTask = null;
            if (probabilities != null) {
                judged = own;
                var all = new double[seen];
                Arrays.fill(all, Double.NaN);
                for (int i = 0; i < asks.size(); i++) {
                    int position = asks.get(i);
                    all[position] = unheard.contains(position) ? Math.max(probabilities[i], DecisionPrompts.UNKNOWN) : probabilities[i];
                }
                var useful = new ArrayList<SearchPlan.Hit>();
                for (int i : DecisionPrompts.pick(all, found.size(), found.size())) {
                    useful.add(found.get(i));
                }
                judged.addAll(SearchPlan.share(useful, SearchPlan.Hit::date, plan.getTimes()).subList(0, Math.max(0, Math.min(useful.size(), maxHits - own.size()))));
            }
            next();
        });
    }

    /** Empty if the recording has not been written down yet. */
    private static String getSaid(MessageObject recording) {
        VoiceReader.fill(recording);
        var message = recording.messageOwner;
        return message.voiceTranscriptionFinal && message.voiceTranscription != null ? message.voiceTranscription.trim() : "";
    }

    /** Everything of the days that are asked about, the newest messages first. @param max of the chosen messages together with these */
    private void readPeriod(SearchPlan.Range time, int offsetId, int max) {
        listener.onProgress(LocaleController.getString(R.string.AiAskReading));
        request(getHistory(offsetId, offsetId == 0 ? time.before() : 0, 0, PAGE), found -> {
            int lowest = Integer.MAX_VALUE;
            boolean goesOn = !found.isEmpty();
            for (var message : found) {
                lowest = Math.min(lowest, message.id);
                if (message.date < time.after() || chosen.size() >= max) {
                    goesOn = false;
                } else if (!given.contains(message.id)) {
                    chosen.put(message.id, LATEST_RANK + chosen.size());
                }
            }
            if (goesOn && lowest != offsetId) {
                readPeriod(time, lowest, max);
            } else {
                next();
            }
        });
    }

    private void addSearch(List<Consumer<Runnable>> searches, String word, long person, int score) {
        var controller = MessagesController.getInstance(account);
        var from = person == 0 ? null : controller.getInputPeer(person);
        if (from instanceof TLRPC.TL_inputPeerEmpty) {
            return;
        }
        for (var time : plan.getTimes()) {
            searches.add(onDone -> search(word, person, from, time, score, onDone));
        }
    }

    private void search(String word, long person, TLRPC.InputPeer from, SearchPlan.Range time, int score, Runnable onDone) {
        listener.onProgress(LocaleController.formatString(R.string.AiAskFinding, word.isEmpty() ? people.get(person) : word));
        var req = new TLRPC.TL_messages_search();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.q = word;
        req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        req.limit = FOUND_BY_WORD;
        req.min_date = time.after();
        req.max_date = time.before();
        if (from != null) {
            req.from_id = from;
            req.flags |= 1;
        }
        if (topicId != 0) {
            req.top_msg_id = (int) topicId;
            req.flags |= 2;
        }
        request(req, found -> {
            for (var message : found) {
                hit(message, score);
            }
            onDone.run();
        });
    }

    private void hit(TLRPC.Message message, int score) {
        if (!given.contains(message.id) && plan.contains(message.date)) {
            SearchPlan.count(hits, message.id, message.date, score);
        }
    }

    /** The best of the found messages, what is written around them and what they reply to. */
    private void choose() {
        var best = judged != null ? judged : SearchPlan.choose(hits.values(), maxHits, plan.getTimes());
        var replied = new LinkedHashMap<Integer, Integer>();
        for (int i = 0; i < best.size(); i++) {
            int id = best.get(i).id();
            chosen.put(id, i);
            var reply = messages.get(id).reply_to;
            if (reply != null && reply.reply_to_peer_id == null && reply.reply_to_msg_id > 0 && reply.reply_to_msg_id != topicId) {
                replied.putIfAbsent(reply.reply_to_msg_id, i + 1);
            }
        }
        if (plan.latest) {
            addLatest(maxLatest);
        }
        if (best.isEmpty()) {
            return;
        }
        listener.onProgress(LocaleController.getString(R.string.AiAskReading));
        var chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
        boolean ownIds = topicId == 0 && ChatObject.isChannel(chat);
        var ids = new LinkedHashSet<Integer>();
        var reads = new ArrayList<Consumer<Runnable>>();
        for (var cluster : SearchPlan.cluster(best, maxClusters)) {
            int newest = latest.indexOf(cluster.to());
            int oldest = latest.indexOf(cluster.from());
            if (newest >= 0 && oldest >= 0 && (complete || oldest + AROUND < latest.size())) {
                // loaded already
                SearchPlan.spread(chosen, latest.subList(Math.max(0, newest - AROUND), Math.min(latest.size(), oldest + AROUND + 1)), false);
            } else if (ownIds) {
                // the messages of a channel are numbered without gaps: many places with one request
                for (int id = Math.max(1, cluster.from() - AROUND); id <= Math.min(cluster.to(), cluster.from() + PAGE / 2) + AROUND; id++) {
                    ids.add(id);
                }
            } else {
                reads.add(onDone -> request(getHistory(cluster.to(), 0, -AROUND, AROUND * 2 + Math.min(PAGE / 2, cluster.to() - cluster.from())), around -> {
                    addAround(around, false);
                    onDone.run();
                }));
            }
        }
        replied.keySet().removeIf(id -> {
            if (messages.containsKey(id)) {
                chosen.merge(id, replied.get(id), Math::min);
            }
            return chosen.containsKey(id);
        });
        if (ownIds) {
            ids.addAll(replied.keySet());
        } else if (!replied.isEmpty()) {
            addMessages(reads, new ArrayList<>(replied.keySet()), replied);
        }
        var wanted = new ArrayList<>(ids);
        for (int from = 0; from < wanted.size(); from += PAGE) {
            addMessages(reads, wanted.subList(from, Math.min(wanted.size(), from + PAGE)), replied);
        }
        addTogether(reads);
    }

    private void addMessages(List<Consumer<Runnable>> reads, List<Integer> ids, Map<Integer, Integer> replied) {
        reads.add(onDone -> request(getMessages(ids), found -> {
            for (var message : found) {
                if (replied.containsKey(message.id)) {
                    chosen.merge(message.id, replied.get(message.id), Math::min);
                }
            }
            addAround(found, true);
            onDone.run();
        }));
    }

    private void addAround(List<TLRPC.Message> around, boolean byId) {
        var ids = new ArrayList<Integer>();
        for (var message : around) {
            ids.add(message.id);
        }
        SearchPlan.spread(chosen, ids, byId);
    }

    private boolean isInTime(TLRPC.Message message) {
        return message.date >= from && (to == 0 || message.date < to);
    }

    /** Only of the time that is asked about: the model is told that there is nothing else. */
    private void addLatest(int count) {
        for (int i = 0; i < Math.min(count, latest.size()); i++) {
            int id = latest.get(i);
            if (!given.contains(id) && (plan == null || plan.contains(messages.get(id).date))) {
                chosen.merge(id, LATEST_RANK + i, Math::min);
            }
        }
    }

    /** The message that the question is about and the ones around it are needed whatever time is chosen. */
    private Set<Integer> getNear() {
        if (about == null || !chosen.containsKey(about.id)) {
            return Collections.emptySet();
        }
        var ids = new ArrayList<>(chosen.keySet());
        Collections.sort(ids);
        int place = ids.indexOf(about.id);
        return new HashSet<>(ids.subList(Math.max(0, place - AROUND), Math.min(ids.size(), place + AROUND + 1)));
    }

    private void deliver() {
        if (chosen.isEmpty() && answered == 0 && lastError != null) {
            listener.onFailed(null, lastError);
            return;
        }
        if (chosen.isEmpty() && canGoOn() && !latest.isEmpty()) {
            find();
            return;
        }
        if (chosen.isEmpty() && given.isEmpty()) {
            // the last hope
            addLatest(maxLatest);
        }
        // also around a found one, and what it replies to
        var near = getNear();
        chosen.keySet().removeIf(id -> !isInTime(messages.get(id)) && !near.contains(id));
        var result = new TLRPC.TL_messages_messages();
        var ids = new ArrayList<>(chosen.keySet());
        Collections.sort(ids);
        for (int id : ids) {
            result.messages.add(messages.get(id));
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        listener.onFound(result, new HashMap<>(chosen));
    }

    // --- requests ---

    private TLObject getHistory(int offsetId, int offsetDate, int addOffset, int limit) {
        var peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        if (topicId != 0) {
            var req = new TLRPC.TL_messages_getReplies();
            req.peer = peer;
            req.msg_id = (int) topicId;
            req.offset_id = offsetId;
            req.offset_date = offsetDate;
            req.add_offset = addOffset;
            req.limit = limit;
            return req;
        }
        var req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = offsetId;
        req.offset_date = offsetDate;
        req.add_offset = addOffset;
        req.limit = limit;
        return req;
    }

    private TLObject getMessages(List<Integer> ids) {
        var chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
        if (ChatObject.isChannel(chat)) {
            var req = new TLRPC.TL_channels_getMessages();
            req.channel = MessagesController.getInputChannel(chat);
            req.id.addAll(ids);
            return req;
        }
        var req = new TLRPC.TL_messages_getMessages();
        req.id.addAll(ids);
        return req;
    }

    private void send(TLObject request, RequestDelegate onDone) {
        int[] token = new int[1];
        token[0] = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (cancelled) {
                return;
            }
            tokens.remove(token[0]);
            onDone.run(response, error);
        }));
        tokens.add(token[0]);
    }

    /** A request that fails gives nothing, and the others go on. */
    private void request(TLObject request, Utilities.Callback<List<TLRPC.Message>> onDone) {
        send(request, (response, error) -> {
            var found = new ArrayList<TLRPC.Message>();
            if (response instanceof TLRPC.messages_Messages res) {
                answered++;
                // the number of all of them is told only if there are more
                complete |= latest.isEmpty() && res.count <= res.messages.size();
                remember(res.users, res.chats);
                for (var message : res.messages) {
                    // the ids of private chats and small groups are common to all of them
                    if (message != null && !(message instanceof TLRPC.TL_messageEmpty) && MessageObject.getDialogId(message) == dialogId) {
                        messages.put(message.id, message);
                        found.add(message);
                    }
                }
            } else if (error != null) {
                lastError = error.text;
            }
            onDone.run(found);
        });
    }

    private void remember(List<TLRPC.User> newUsers, List<TLRPC.Chat> newChats) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(new ArrayList<>(newUsers), true);
        controller.putChats(new ArrayList<>(newChats), true);
        for (var user : newUsers) {
            users.put(user.id, user);
        }
        for (var chat : newChats) {
            chats.put(chat.id, chat);
        }
    }
}

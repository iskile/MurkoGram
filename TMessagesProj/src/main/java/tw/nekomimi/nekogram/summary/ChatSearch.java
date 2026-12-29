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
import java.util.TimeZone;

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
    // with the ranks
    private final HashMap<Integer, Integer> chosen = new HashMap<>();
    private String aboutText;
    private String aboutPart = "";
    // the best of the hits, null if only the number of the searches tells it
    private List<SearchPlan.Hit> judged;
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private SearchPlan plan;
    private int round;
    // of the searches
    private int answered;
    private String lastError;
    // the latest messages are the whole chat
    private boolean complete;
    private int requestToken;
    private AiClient.Task aiTask;
    private boolean cancelled;
    // the message that the question is about, null if it is about the chat
    private TLRPC.Message about;
    private int aboutChars;
    private String fallback;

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

    @Override
    public boolean isBusy() {
        return !cancelled && (requestToken != 0 || aiTask != null);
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
        chosen.clear();
        steps.clear();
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
                if (complete && !found.isEmpty() && fits(found)) {
                    // the model gets the whole chat
                    round = MAX_ROUNDS;
                    if (about != null && latest.contains(about.id)) {
                        // if not all of it fits after all, what stands next to the message stays
                        chosen.put(about.id, 0);
                        SearchPlan.spread(chosen, latest, false);
                    } else {
                        addLatest(latest.size(), 0);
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
        var system = SearchPlan.system(selfName, maxWords, about != null);
        var user = SearchPlan.user(title, type, now, TimeZone.getDefault(), names, examples, earlier, question, words);
        aiTask = AiClient.complete(target, system, user, (answer, error) -> {
            if (cancelled) {
                return;
            }
            aiTask = null;
            // the content filter of AICore can stop this too: then the words of the question are looked for
            if (error != null && !(error instanceof AiCoreClient.BlockedException)) {
                listener.onFailed(error, error.getLocalizedMessage());
                return;
            }
            plan = SearchPlan.parse(answer == null ? "" : answer.getText(), question, fallback == null ? question : fallback, names, words, TimeZone.getDefault());
            if (about != null && plan.words.isEmpty() && plan.people.isEmpty()) {
                // with nothing to look for, what stands next to the message tells more than the newest messages of the chat
                plan.latest = false;
            }
            plan.limit(from, to);
            findPeople();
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
                requestToken = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (cancelled) {
                        return;
                    }
                    requestToken = 0;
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
                }));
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

    private void addSearches() {
        answered = 0;
        lastError = null;
        var searched = new ArrayList<>(plan.words.subList(0, Math.min(maxWords, plan.words.size())));
        words.addAll(searched);
        if (about != null && round == 1) {
            // no search can find it more times
            hit(about, ABOUT_SCORE);
        }
        for (var word : searched) {
            addSearch(word, 0, 2);
        }
        for (long person : people.keySet()) {
            for (var word : searched.subList(0, Math.min(WORDS_WITH_PERSON, searched.size()))) {
                addSearch(word, person, 3);
            }
            if (round == 1) {
                addSearch("", person, 1);
            }
        }
        if (searched.isEmpty() && people.isEmpty() && (plan.after > 0 || plan.before > 0)) {
            steps.add(() -> readPeriod(0));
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
        var found = SearchPlan.choose(hits.values(), Math.max(maxHits, Decisions.getMaxItems()));
        // the message itself is needed in any case
        var own = new ArrayList<SearchPlan.Hit>();
        found.removeIf(hit -> about != null && hit.id() == about.id && own.add(hit));
        String asked = DecisionPrompts.useful(question, describe(), about != null, !aboutPart.isEmpty());
        var items = new ArrayList<Decisions.Item>();
        // the positions of the items: what is said in a voice message can be unknown
        var asks = new ArrayList<Integer>();
        // only the caption is known: it can speak for the recording, but not against it
        var unheard = new HashSet<Integer>();
        for (int i = 0; i < found.size() && i < Decisions.getMaxItems(); i++) {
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
        int seen = Math.min(found.size(), Decisions.getMaxItems());
        listener.onProgress(LocaleController.getString(R.string.AiDecisionsChoosing));
        aiTask = Decisions.ask(items, (probabilities, error) -> {
            aiTask = null;
            if (probabilities != null) {
                judged = own;
                var all = new double[seen];
                Arrays.fill(all, Double.NaN);
                for (int i = 0; i < asks.size(); i++) {
                    int position = asks.get(i);
                    all[position] = unheard.contains(position) ? Math.max(probabilities[i], DecisionPrompts.UNKNOWN) : probabilities[i];
                }
                for (int i : DecisionPrompts.pick(all, found.size(), maxHits - own.size())) {
                    judged.add(found.get(i));
                }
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

    /** Everything of the days that are asked about, the newest messages first. */
    private void readPeriod(int offsetId) {
        listener.onProgress(LocaleController.getString(R.string.AiAskReading));
        request(getHistory(offsetId, offsetId == 0 ? plan.before : 0, 0, PAGE), found -> {
            int lowest = Integer.MAX_VALUE;
            boolean goesOn = !found.isEmpty();
            for (var message : found) {
                lowest = Math.min(lowest, message.id);
                if (message.date < plan.after || chosen.size() >= maxPeriod) {
                    goesOn = false;
                } else if (!given.contains(message.id)) {
                    chosen.put(message.id, LATEST_RANK + chosen.size());
                }
            }
            if (goesOn && lowest != offsetId) {
                readPeriod(lowest);
            } else {
                next();
            }
        });
    }

    private void addSearch(String word, long person, int score) {
        var controller = MessagesController.getInstance(account);
        var from = person == 0 ? null : controller.getInputPeer(person);
        if (from instanceof TLRPC.TL_inputPeerEmpty) {
            return;
        }
        steps.add(() -> {
            listener.onProgress(LocaleController.formatString(R.string.AiAskFinding, word.isEmpty() ? people.get(person) : word));
            var req = new TLRPC.TL_messages_search();
            req.peer = controller.getInputPeer(dialogId);
            req.q = word;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.limit = FOUND_BY_WORD;
            req.min_date = plan.after;
            req.max_date = plan.before;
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
                next();
            });
        });
    }

    private void hit(TLRPC.Message message, int score) {
        if (!given.contains(message.id) && message.date >= plan.after && (plan.before == 0 || message.date < plan.before)) {
            SearchPlan.count(hits, message.id, message.date, score);
        }
    }

    /** The best of the found messages, what is written around them and what they reply to. */
    private void choose() {
        var best = judged != null ? judged : SearchPlan.choose(hits.values(), maxHits);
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
            addLatest(maxLatest, plan.after);
        }
        if (best.isEmpty()) {
            return;
        }
        listener.onProgress(LocaleController.getString(R.string.AiAskReading));
        var chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
        boolean ownIds = topicId == 0 && ChatObject.isChannel(chat);
        var ids = new LinkedHashSet<Integer>();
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
                steps.add(() -> request(getHistory(cluster.to(), 0, -AROUND, AROUND * 2 + Math.min(PAGE / 2, cluster.to() - cluster.from())), around -> addAround(around, false)));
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
            addMessages(new ArrayList<>(replied.keySet()), replied);
        }
        var wanted = new ArrayList<>(ids);
        for (int from = 0; from < wanted.size(); from += PAGE) {
            addMessages(wanted.subList(from, Math.min(wanted.size(), from + PAGE)), replied);
        }
    }

    private void addMessages(List<Integer> ids, Map<Integer, Integer> replied) {
        steps.add(() -> request(getMessages(ids), found -> {
            for (var message : found) {
                if (replied.containsKey(message.id)) {
                    chosen.merge(message.id, replied.get(message.id), Math::min);
                }
            }
            addAround(found, true);
        }));
    }

    private void addAround(List<TLRPC.Message> around, boolean byId) {
        var ids = new ArrayList<Integer>();
        for (var message : around) {
            ids.add(message.id);
        }
        SearchPlan.spread(chosen, ids, byId);
        next();
    }

    private boolean isInTime(TLRPC.Message message) {
        return message.date >= from && (to == 0 || message.date < to);
    }

    private void addLatest(int count, int after) {
        for (int i = 0; i < Math.min(count, latest.size()); i++) {
            int id = latest.get(i);
            if (!given.contains(id) && messages.get(id).date >= after) {
                chosen.merge(id, LATEST_RANK + i, Math::min);
            }
        }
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
            addLatest(maxLatest, 0);
        }
        // also around a found one, and what it replies to
        chosen.keySet().removeIf(id -> !isInTime(messages.get(id)));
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

    /** A request that fails gives nothing, and the others go on. */
    private void request(TLObject request, Utilities.Callback<List<TLRPC.Message>> onDone) {
        requestToken = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (cancelled) {
                return;
            }
            requestToken = 0;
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
        }));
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

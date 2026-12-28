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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TimeZone;
import java.util.TreeMap;

/**
 * Finds the messages of a chat that can answer a question: a model tells what to look for, see {@link SearchPlan}, the
 * search of Telegram finds it, and the messages around are loaded too. If the answer is not there, the next round looks
 * for something else. UI thread.
 */
final class ChatSearch {

    interface Listener {
        void onProgress(String status);

        /** The messages are in the order of time; there are none if nothing is found. */
        void onFound(TLRPC.messages_Messages found);

        void onFailed(Throwable error, String message);
    }

    private static final int MAX_ROUNDS = 2;
    private static final int PAGE = 100;
    private static final int FOUND_BY_WORD = 40;
    private static final int WORDS_WITH_PERSON = 3;
    private static final int AROUND = 8;
    private static final int EXAMPLES = 8;
    // a model on the phone reads less
    private final int maxWords;
    private final int maxHits;
    private final int maxClusters;
    private final int maxLatest;

    private final int account;
    private final AiClient.Target target;
    private final long dialogId;
    private final long topicId;
    private final String title;
    private final String type;
    private final String selfName;
    private final String question;
    private final String earlier;
    private final Listener listener;

    private final TreeMap<Integer, TLRPC.Message> messages = new TreeMap<>();
    private final LinkedHashMap<Long, TLRPC.User> users = new LinkedHashMap<>();
    private final HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
    private final ArrayList<Integer> latest = new ArrayList<>();
    // what the model has read, the next round is about other messages
    private final HashSet<Integer> given = new HashSet<>();
    private final LinkedHashSet<String> words = new LinkedHashSet<>();
    private final LinkedHashMap<Long, String> people = new LinkedHashMap<>();
    // of this round
    private final HashMap<Integer, SearchPlan.Hit> hits = new HashMap<>();
    private final LinkedHashSet<Integer> chosen = new LinkedHashSet<>();
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private SearchPlan plan;
    private int round;
    private int answered;
    private String lastError;
    private int requestToken;
    private AiClient.Task aiTask;
    private boolean cancelled;

    ChatSearch(int account, AiClient.Target target, long dialogId, long topicId, String title, String type, String selfName, String question, String earlier, Listener listener) {
        this.account = account;
        this.target = target;
        this.dialogId = dialogId;
        this.topicId = topicId;
        this.title = title;
        this.type = type;
        this.selfName = selfName;
        this.question = question;
        this.earlier = earlier;
        this.listener = listener;
        maxWords = target.isDevice ? 5 : SearchPlan.MAX_WORDS;
        maxHits = target.isDevice ? 12 : 48;
        maxClusters = target.isDevice ? 4 : 10;
        maxLatest = target.isDevice ? 30 : PAGE;
    }

    boolean isBusy() {
        return !cancelled && (requestToken != 0 || aiTask != null);
    }

    boolean canGoOn() {
        return round < MAX_ROUNDS;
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

    /** What has been looked for, empty if only the latest messages have been read. */
    String describe() {
        var text = new StringBuilder(String.join(", ", words));
        if (!people.isEmpty()) {
            text.append(text.length() == 0 ? "" : " · ").append(String.join(", ", people.values()));
        }
        return text.toString();
    }

    /** The next round, or the first one. */
    void find() {
        round++;
        hits.clear();
        chosen.clear();
        steps.clear();
        answered = 0;
        lastError = null;
        if (round == 1) {
            listener.onProgress(LocaleController.getString(R.string.AiAskPlanning));
            request(getHistory(0, 0, 0, PAGE), found -> {
                for (var message : found) {
                    latest.add(message.id);
                }
                makePlan();
            });
        } else {
            makePlan();
        }
    }

    private void makePlan() {
        if (latest.isEmpty() && round == 1) {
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
            if (message.message != null && message.message.length() > 3 && examples.size() < EXAMPLES) {
                examples.add(message.message);
            }
            var user = users.get(MessageObject.getFromChatId(message));
            if (user != null && !user.self) {
                names.add(UnreadSummaryHelper.getPersonName(user));
            }
        }
        Collections.reverse(examples);
        long now = ConnectionsManager.getInstance(account).getCurrentTime();
        var system = SearchPlan.system(selfName);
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
            plan = SearchPlan.parse(answer == null ? "" : answer.getText(), question, names, words, TimeZone.getDefault());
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
                plan.words.add(name);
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
                        plan.words.add(name);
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
        var searched = new ArrayList<>(plan.words.subList(0, Math.min(maxWords, plan.words.size())));
        words.addAll(searched);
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
        if (searched.isEmpty() && people.isEmpty() && plan.before > 0) {
            // everything of these days
            steps.add(() -> request(getHistory(0, plan.before, 0, PAGE), found -> {
                for (var message : found) {
                    hit(message, 1);
                }
                next();
            }));
        }
        steps.add(() -> {
            choose();
            next();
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
        var best = SearchPlan.choose(hits.values(), maxHits);
        var replied = new ArrayList<Integer>();
        for (var hit : best) {
            chosen.add(hit.id());
            var reply = messages.get(hit.id()).reply_to;
            if (reply != null && reply.reply_to_peer_id == null && reply.reply_to_msg_id > 0 && reply.reply_to_msg_id != topicId) {
                replied.add(reply.reply_to_msg_id);
            }
        }
        if (plan.latest) {
            for (int id : latest.subList(0, Math.min(maxLatest, latest.size()))) {
                if (!given.contains(id) && messages.get(id).date >= plan.after) {
                    chosen.add(id);
                }
            }
        }
        if (best.isEmpty()) {
            return;
        }
        listener.onProgress(LocaleController.getString(R.string.AiAskReading));
        for (var cluster : SearchPlan.cluster(best, maxClusters)) {
            steps.add(() -> request(getHistory(cluster.to(), 0, -AROUND, AROUND * 2 + Math.min(PAGE / 2, cluster.to() - cluster.from())), this::add));
        }
        replied.removeIf(chosen::contains);
        if (!replied.isEmpty()) {
            steps.add(() -> request(getMessages(replied), this::add));
        }
    }

    private void add(List<TLRPC.Message> around) {
        for (var message : around) {
            chosen.add(message.id);
        }
        next();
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
            chosen.addAll(latest.subList(0, Math.min(maxLatest, latest.size())));
        }
        var result = new TLRPC.TL_messages_messages();
        var ids = new ArrayList<>(chosen);
        Collections.sort(ids);
        for (int id : ids) {
            result.messages.add(messages.get(id));
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        given.addAll(ids);
        listener.onFound(result);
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
        ids = ids.subList(0, Math.min(PAGE, ids.size()));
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

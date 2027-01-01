package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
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
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Finds what people have told each other in the groups of the user: looks for single words in all of them, and reads the
 * answers around the messages that have them. Only the groups that the user has allowed, see {@link SearchGroups}. UI thread.
 */
public final class GroupSearch {

    interface Listener {
        void onProgress(String status);

        /** @param refused Telegram has stopped it */
        void onEnd(TLRPC.messages_Messages messages, boolean refused);
    }

    private record Step(String words, SearchPlan.Range time, long dialogId) {
    }

    private record Key(long dialogId, int id) {
    }

    private static final class Hit {
        final TLRPC.Message message;
        final long dialogId;
        final long topicId;
        final Set<String> words = new HashSet<>();

        Hit(TLRPC.Message message, long dialogId, long topicId) {
            this.message = message;
            this.dialogId = dialogId;
            this.topicId = topicId;
        }
    }

    static final int MAX_WORDS = 6;
    private static final int MAX_STEPS = 12;
    private static final int FOUND = 100;
    // the groups of the town are searched one by one if the others have filled the answer of Telegram
    private static final int MAX_TOWN_GROUPS = 2;
    private static final int MAX_HITS = 10;
    private static final int DEVICE_HITS = 3;
    private static final int AT_ONCE = 4;
    // around a found message: the answers come after it
    private static final int AFTER = 80;
    private static final int BEFORE = 10;
    // with fewer messages after it the answers can be missing
    private static final int ENOUGH_AFTER = 12;
    private static final int MAX_THREAD = 40;
    private static final int LINE_CHARS = 30;
    private static final int LINE_TOKENS = 25;
    private static final int BLOCKED = 100;
    private static final int DAY = 24 * 60 * 60;

    private final int account;
    private final boolean isDevice;
    private final int maxChars;
    private final int maxTokens;
    private final Predicate<TLRPC.Message> isNew;
    private final Listener listener;
    private final SearchGroups allowed;
    private final String town = SearchGroups.getStem(NekoConfig.aiTown);
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final ArrayDeque<Hit> waiting = new ArrayDeque<>();
    private final LinkedHashMap<Key, Hit> hits = new LinkedHashMap<>();
    // the best ones
    private final ArrayList<Hit> chosen = new ArrayList<>();
    private final Map<Long, Map<Integer, TLRPC.Message>> loaded = new HashMap<>();
    private final Map<Long, TLRPC.User> users = new LinkedHashMap<>();
    private final Map<Long, TLRPC.Chat> chats = new LinkedHashMap<>();
    private final Set<Long> blocked = new HashSet<>();
    private final Set<Integer> tokens = new HashSet<>();
    private boolean townAdded;
    private boolean refused;
    private boolean cancelled;

    /**
     * @param maxTokens 0 without a limit
     * @param isNew     the model has not got the message yet
     */
    GroupSearch(int account, boolean isDevice, int maxChars, int maxTokens, Predicate<TLRPC.Message> isNew, Listener listener) {
        this.account = account;
        this.isDevice = isDevice;
        this.maxChars = maxChars;
        this.maxTokens = maxTokens;
        this.isNew = isNew;
        this.listener = listener;
        allowed = NekoConfig.getAiSearchGroups(UserConfig.getInstance(account).getClientUserId());
    }

    void find(List<String> words, List<SearchPlan.Range> times) {
        for (var word : words) {
            for (var time : times) {
                if (steps.size() < MAX_STEPS) {
                    steps.add(new Step(word, time, 0));
                }
            }
        }
        if (MessagesController.getInstance(account).blockedEndReached) {
            searchNext();
        } else {
            loadBlocked(0);
        }
    }

    /** Telegram itself loads only the beginning of the list, and nobody of it may get to a model. */
    private void loadBlocked(int offset) {
        var request = new TLRPC.TL_contacts_getBlocked();
        request.offset = offset;
        request.limit = BLOCKED;
        send(request, (response, error) -> {
            if (!(response instanceof TLRPC.contacts_Blocked list)) {
                FileLog.e("cannot load the blocked people: " + (error == null ? null : error.text));
                refused = true;
                finish();
                return;
            }
            for (var peer : list.blocked) {
                blocked.add(MessageObject.getPeerId(peer.peer_id));
            }
            if (list.blocked.size() < BLOCKED) {
                searchNext();
            } else {
                loadBlocked(offset + BLOCKED);
            }
        });
    }

    void cancel() {
        cancelled = true;
        steps.clear();
        waiting.clear();
        for (int token : tokens) {
            ConnectionsManager.getInstance(account).cancelRequest(token, true);
        }
        tokens.clear();
    }

    /** What is said there may be read by others only if the group itself is open, or the user has chosen it. */
    public static boolean canRead(int account, SearchGroups allowed, long dialogId, TLRPC.Chat chat) {
        return isGroup(chat) && !chat.noforwards && !MessagesController.getInstance(account).isPeerNoForwards(dialogId)
                // the digests of the app tell about other chats
                && !DailyDigest.hasPosts(account, dialogId) && allowed.isOn(dialogId, ChatObject.isPublic(chat));
    }

    /** A group where the user is. */
    public static boolean isGroup(TLRPC.Chat chat) {
        return chat != null && !ChatObject.isNotInChat(chat) && !ChatObject.isChannelAndNotMegaGroup(chat) && !chat.monoforum && chat.migrated_to == null;
    }

    private boolean canRead(long dialogId) {
        var chat = MessagesController.getInstance(account).getChat(-dialogId);
        return dialogId < 0 && canRead(account, allowed, dialogId, chat == null ? chats.get(-dialogId) : chat);
    }

    // --- the words ---

    private void searchNext() {
        var step = steps.poll();
        if (step == null) {
            chooseHits();
            return;
        }
        listener.onProgress(LocaleController.formatString(R.string.AiFindGroupsFinding, step.words));
        TLObject request = step.dialogId == 0 ? PostSearch.createRequest(false, step.words, step.time, FOUND) : createRequest(step);
        send(request, (response, error) -> {
            if (step.dialogId == 0) {
                PostSearch.keep(account, error);
            }
            if (response instanceof TLRPC.messages_Messages found) {
                addHits(step, found);
                if (step.dialogId == 0 && found.messages.size() >= FOUND) {
                    addTown(step);
                }
            } else if (error != null && PostSearch.isRefused(error)) {
                // the next ones would fail too; what is found can still be read
                refused = true;
                steps.clear();
            }
            searchNext();
        });
    }

    private TLObject createRequest(Step step) {
        var request = new TLRPC.TL_messages_search();
        request.peer = MessagesController.getInstance(account).getInputPeer(step.dialogId);
        request.q = step.words;
        request.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        request.min_date = Math.max(0, step.time.after() - 1);
        request.max_date = step.time.before();
        request.limit = FOUND;
        return request;
    }

    private void addTown(Step step) {
        if (town.isEmpty()) {
            return;
        }
        int added = 0;
        for (var dialog : new ArrayList<>(MessagesController.getInstance(account).getAllDialogs())) {
            var chat = dialog.id < 0 ? MessagesController.getInstance(account).getChat(-dialog.id) : null;
            if (added < MAX_TOWN_GROUPS && steps.size() < MAX_STEPS && chat != null && SearchGroups.isOfTown(chat.title, town) && canRead(dialog.id)) {
                steps.add(new Step(step.words, step.time, dialog.id));
                added++;
            }
        }
    }

    private void addHits(Step step, TLRPC.messages_Messages found) {
        addPeople(found);
        for (var message : found.messages) {
            long dialogId = MessageObject.getDialogId(message);
            if (isText(message) && step.time.contains(message.date) && canRead(dialogId) && isNew.test(message)) {
                hits.computeIfAbsent(new Key(dialogId, message.id), key -> new Hit(message, dialogId, getTopicId(dialogId, message))).words.add(step.words);
            }
        }
    }

    private void addPeople(TLRPC.messages_Messages found) {
        for (var user : found.users) {
            users.put(user.id, user);
        }
        for (var chat : found.chats) {
            chats.put(chat.id, chat);
        }
    }

    /** Not of somebody that the user has blocked. */
    private boolean isText(TLRPC.Message message) {
        if (message == null || message instanceof TLRPC.TL_messageService || message instanceof TLRPC.TL_messageEmpty || message.noforwards || UnreadSummaryHelper.getText(message).isEmpty()) {
            return false;
        }
        long sender = MessageObject.getFromChatId(message);
        return !blocked.contains(sender) && MessagesController.getInstance(account).blockePeers.indexOfKey(sender) < 0;
    }

    private long getTopicId(long dialogId, TLRPC.Message message) {
        var chat = MessagesController.getInstance(account).getChat(-dialogId);
        return ChatObject.isForum(chat == null ? chats.get(-dialogId) : chat) ? MessageObject.getTopicId(account, message, true) : 0;
    }

    // --- the answers ---

    private void chooseHits() {
        int present = ConnectionsManager.getInstance(account).getCurrentTime();
        var sorted = new ArrayList<>(hits.values());
        var scores = new HashMap<Hit, Integer>();
        for (var hit : sorted) {
            scores.put(hit, getScore(hit, present));
        }
        Collections.sort(sorted, (a, b) -> {
            int order = Integer.compare(scores.get(b), scores.get(a));
            return order != 0 ? order : Integer.compare(b.message.date, a.message.date);
        });
        int max = isDevice ? DEVICE_HITS : MAX_HITS;
        for (var hit : sorted) {
            // the next ones of the same talk come with this one
            if (chosen.size() < max && !isNear(hit)) {
                chosen.add(hit);
            }
        }
        waiting.addAll(chosen);
        if (waiting.isEmpty()) {
            finish();
            return;
        }
        for (int i = 0; i < AT_ONCE; i++) {
            loadNext();
        }
    }

    private boolean isNear(Hit hit) {
        for (var other : chosen) {
            if (other.dialogId == hit.dialogId && other.topicId == hit.topicId && Math.abs(other.message.date - hit.message.date) <= 15 * 60) {
                return true;
            }
        }
        return false;
    }

    private int getScore(Hit hit, int present) {
        var chat = MessagesController.getInstance(account).getChat(-hit.dialogId);
        int age = (present - hit.message.date) / DAY;
        int replies = hit.message.replies == null ? 0 : hit.message.replies.replies;
        int score = Math.min(3, hit.words.size()) * 2;
        score += chat != null && SearchGroups.isOfTown(chat.title, town) ? 4 : 0;
        score += age <= 31 ? 2 : age <= 366 ? 1 : age > 3 * 366 ? -2 : 0;
        // a question with answers, or an answer
        score += replies > 0 ? 2 : 0;
        score += UnreadSummaryHelper.getReplyToId(hit.message) != 0 || UnreadSummaryHelper.getText(hit.message).indexOf('?') >= 0 ? 1 : 0;
        return score;
    }

    private void loadNext() {
        var hit = waiting.poll();
        while (hit != null && isLoaded(hit)) {
            hit = waiting.poll();
        }
        if (hit == null) {
            return;
        }
        listener.onProgress(LocaleController.formatString(R.string.AiFindGroupsReading, chosen.size() - waiting.size(), chosen.size()));
        long dialogId = hit.dialogId;
        send(createRequest(hit), (response, error) -> {
            if (response instanceof TLRPC.messages_Messages around) {
                addPeople(around);
                var messages = loaded.computeIfAbsent(dialogId, key -> new HashMap<>());
                for (var message : around.messages) {
                    messages.put(message.id, message);
                }
            } else if (error != null) {
                FileLog.e("cannot read the answers in a group: " + error.text);
                if (PostSearch.isRefused(error)) {
                    refused = true;
                    waiting.clear();
                }
            }
            loadNext();
            if (tokens.isEmpty()) {
                finish();
            }
        });
    }

    private boolean isLoaded(Hit hit) {
        var messages = loaded.get(hit.dialogId);
        if (messages == null || !messages.containsKey(hit.message.id)) {
            return false;
        }
        int after = 0;
        for (int id : messages.keySet()) {
            after += id > hit.message.id ? 1 : 0;
        }
        return after >= ENOUGH_AFTER;
    }

    private TLObject createRequest(Hit hit) {
        var peer = MessagesController.getInstance(account).getInputPeer(hit.dialogId);
        int replyToId = UnreadSummaryHelper.getReplyToId(hit.message);
        // the question that it answers, and what the others have answered
        int from = replyToId > 0 && hit.message.id - replyToId < AFTER - ENOUGH_AFTER ? replyToId : hit.message.id;
        // the first topic has the messages that belong to none
        if (hit.topicId > 1) {
            var request = new TLRPC.TL_messages_getReplies();
            request.peer = peer;
            request.msg_id = (int) hit.topicId;
            request.offset_id = from;
            request.add_offset = -AFTER;
            request.limit = AFTER + BEFORE;
            return request;
        }
        var request = new TLRPC.TL_messages_getHistory();
        request.peer = peer;
        request.offset_id = from;
        request.add_offset = -AFTER;
        request.limit = AFTER + BEFORE;
        return request;
    }

    private void finish() {
        var result = new TLRPC.TL_messages_messages();
        var taken = new LinkedHashSet<Key>();
        int chars = 0;
        int spent = 0;
        boolean full = false;
        for (var hit : chosen) {
            var messages = new HashMap<>(loaded.getOrDefault(hit.dialogId, Collections.emptyMap()));
            messages.putIfAbsent(hit.message.id, hit.message);
            var lines = new ArrayList<GroupThreads.Line>();
            for (var message : messages.values()) {
                if (isText(message)) {
                    lines.add(new GroupThreads.Line(message.id, UnreadSummaryHelper.getReplyToId(message), getTopicId(hit.dialogId, message), message.date));
                }
            }
            for (int id : GroupThreads.getIds(hit.message.id, lines, MAX_THREAD)) {
                var message = messages.get(id);
                var key = new Key(hit.dialogId, id);
                if (full || taken.contains(key) || !isNew.test(message)) {
                    continue;
                }
                var text = UnreadSummaryHelper.getText(message);
                text = text.substring(0, Math.min(text.length(), SummaryPrompt.MAX_MESSAGE_CHARS));
                chars += text.length() + LINE_CHARS;
                spent += SummaryPrompt.estimateTokens(text) + LINE_TOKENS;
                full = !taken.isEmpty() && (chars > maxChars || maxTokens > 0 && spent > maxTokens);
                if (!full) {
                    taken.add(key);
                    result.messages.add(message);
                }
            }
        }
        result.users.addAll(users.values());
        result.chats.addAll(chats.values());
        listener.onEnd(result, refused);
    }

    private interface Callback {
        void run(TLObject response, TLRPC.TL_error error);
    }

    private void send(TLObject request, Callback callback) {
        int[] token = new int[1];
        token[0] = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!cancelled) {
                tokens.remove(token[0]);
                callback.run(response, error);
            }
        }), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        tokens.add(token[0]);
    }
}

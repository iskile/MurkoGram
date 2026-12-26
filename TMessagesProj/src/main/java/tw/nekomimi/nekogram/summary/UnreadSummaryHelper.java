package tw.nekomimi.nekogram.summary;

import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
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
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.DialogsActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.settings.NekoAiSettingsActivity;

/**
 * Loads the unread messages of one chat or of a list of chats from the server
 * (nothing is marked as read) and asks the configured AI provider to summarize them.
 */
public class UnreadSummaryHelper {

    private static final int PAGE_SIZE = 100;
    private static final int RECENT_FALLBACK_MESSAGES = 100;
    private static final int DIGEST_MAX_CHATS = 40;
    private static final int DIGEST_MESSAGES_PER_CHAT = 100;
    // an accidentally closed summary is shown again instead of being paid for twice
    private static final long RESULT_CACHE_MS = 10 * 60 * 1000L;

    private static final int KIND_CHAT = 0;
    private static final int KIND_TOPICS = 1;
    private static final int KIND_DIGEST = 2;

    private static String cachedKey;
    private static String cachedText;
    private static long cachedTime;

    /** Where the unread messages of a forum topic start. */
    public static class TopicStart {
        public final long topicId;
        public final String title;
        public final int readMaxId;
        public final int unreadCount;

        TopicStart(TLRPC.TL_forumTopic topic) {
            topicId = topic.id;
            title = topic.title == null ? "" : topic.title;
            readMaxId = topic.read_inbox_max_id;
            unreadCount = topic.unread_count;
        }

        private TopicStart(TopicStart start, int unreadCount) {
            topicId = start.topicId;
            title = start.title;
            readMaxId = start.readMaxId;
            this.unreadCount = unreadCount;
        }
    }

    private static class Source {
        final long dialogId;
        final long topicId;
        final String title;
        final String type;
        // only newer messages are unread, 0 if unknown
        int minId;
        int limit;
        // number of unread messages, 0 if unknown
        final int total;
        // the limit comes from the number of unread messages, not from the settings
        final boolean limitIsCount;
        boolean recentFallback;
        // messages received from the server, including the ones without text
        int loaded;
        int chars;
        // there were more unread messages than were loaded
        boolean cut;
        final ArrayList<SummaryPrompt.Entry> entries = new ArrayList<>();

        Source(long dialogId, long topicId, String title, String type, int minId, int limit, int total, boolean limitIsCount) {
            this.dialogId = dialogId;
            this.topicId = topicId;
            this.title = title;
            this.type = type;
            this.minId = Math.max(0, minId);
            this.limit = Math.max(1, limit);
            this.total = Math.max(0, total);
            this.limitIsCount = limitIsCount;
        }
    }

    private static class Page {
        final ArrayList<SummaryPrompt.Entry> entries = new ArrayList<>();
        int received;
        int lowestId = Integer.MAX_VALUE;
        int chars;
        boolean noforwards;
    }

    /** Secret chats have no server history and are never sent to an AI provider. */
    public static boolean canSummarize(long dialogId) {
        return dialogId != 0 && !DialogObject.isEncryptedDialog(dialogId) && !DialogObject.isFolderDialogId(dialogId);
    }

    /** The last read incoming message of a chat; {@link TLRPC.Dialog#read_inbox_max_id} is not updated after the dialog is loaded. */
    public static int getReadInboxMaxId(MessagesController controller, TLRPC.Dialog dialog) {
        Integer live = controller.dialogs_read_inbox_max.get(dialog.id);
        return Math.max(dialog.read_inbox_max_id, live == null ? 0 : live);
    }

    /** Topics of a forum with unread messages; null if this is not a forum or its topics are not loaded. */
    public static ArrayList<TopicStart> getUnreadTopics(MessagesController controller, long dialogId) {
        if (dialogId >= 0) {
            return null;
        }
        var chat = controller.getChat(-dialogId);
        if (chat == null || !chat.forum) {
            return null;
        }
        var topics = controller.getTopicsController().getTopics(chat.id);
        if (topics == null) {
            return null;
        }
        var result = new ArrayList<TopicStart>();
        for (var topic : topics) {
            if (topic != null && topic.unread_count > 0) {
                result.add(new TopicStart(topic));
            }
        }
        return result;
    }

    /**
     * @param minId       id of the last read incoming message, 0 if unknown
     * @param unreadCount number of unread messages, 0 if unknown; a lower bound when minId is known
     */
    public static void summarizeChat(BaseFragment fragment, long dialogId, long topicId, CharSequence title, int minId, int unreadCount) {
        if (!checkReady(fragment) || !canSummarize(dialogId)) {
            return;
        }
        var controller = fragment.getMessagesController();
        String name = title == null ? "" : title.toString();
        String type = topicId != 0 ? "forum topic" : getDialogType(controller, dialogId);
        int limit = Math.max(1, NekoConfig.aiSummaryMaxMessages);
        Source source;
        if (minId > 0) {
            source = new Source(dialogId, topicId, name, type, minId, limit, unreadCount, false);
        } else if (unreadCount > 0) {
            // the read position is not known, but the unread messages are the newest ones
            source = new Source(dialogId, topicId, name, type, 0, Math.min(limit, unreadCount), unreadCount, true);
        } else {
            source = new Source(dialogId, topicId, name, type, 0, Math.min(limit, RECENT_FALLBACK_MESSAGES), 0, false);
            source.recentFallback = true;
        }
        var sources = new ArrayList<Source>();
        sources.add(source);
        new Job(fragment, sources, title, KIND_CHAT, false).start();
    }

    /**
     * The "all topics" view of a forum: every topic has its own unread messages.
     *
     * @param opened the unread topics at the moment the chat was opened
     * @return false if no topic has unread messages
     */
    public static boolean summarizeTopics(BaseFragment fragment, long dialogId, CharSequence title, List<TopicStart> opened) {
        if (!checkReady(fragment) || !canSummarize(dialogId)) {
            return true;
        }
        // messages keep arriving while the chat is open: the counters grow and other topics become unread
        var current = getUnreadTopics(fragment.getMessagesController(), dialogId);
        var currentById = new HashMap<Long, TopicStart>();
        if (current != null) {
            for (var topic : current) {
                currentById.put(topic.topicId, topic);
            }
        }
        var topics = new ArrayList<TopicStart>();
        for (var topic : opened) {
            var now = currentById.remove(topic.topicId);
            topics.add(now != null && now.unreadCount > topic.unreadCount ? new TopicStart(topic, now.unreadCount) : topic);
        }
        if (current != null) {
            for (var topic : current) {
                if (currentById.containsKey(topic.topicId)) {
                    topics.add(topic);
                }
            }
        }
        if (topics.isEmpty()) {
            return false;
        }
        int perTopic = getDigestLimit();
        String name = title == null ? "" : title.toString();
        var sources = new ArrayList<Source>();
        boolean skipped = false;
        for (var topic : topics) {
            if (sources.size() >= DIGEST_MAX_CHATS) {
                skipped = true;
                break;
            }
            if (topic.readMaxId > 0) {
                // everything after the read position; the counter is from an earlier moment and is not a limit
                sources.add(new Source(dialogId, topic.topicId, name + " / " + topic.title, "forum topic", topic.readMaxId, perTopic, topic.unreadCount, false));
            } else {
                sources.add(new Source(dialogId, topic.topicId, name + " / " + topic.title, "forum topic", 0, Math.min(perTopic, topic.unreadCount), topic.unreadCount, true));
            }
        }
        new Job(fragment, sources, title, KIND_TOPICS, skipped).start();
        return true;
    }

    public static void summarizeDialogs(BaseFragment fragment, List<TLRPC.Dialog> dialogs, CharSequence title) {
        if (!checkReady(fragment)) {
            return;
        }
        var collector = new Collector(fragment.getMessagesController());
        for (var dialog : dialogs) {
            if (dialog instanceof TLRPC.TL_dialogCommunity) {
                // a community shown as one row: its chats are not in the list themselves
                for (var member : collector.controller.getDialogsByCommunity(dialog.community_id)) {
                    collector.add(member);
                }
            } else {
                collector.add(dialog);
            }
        }
        if (collector.sources.isEmpty()) {
            int message = collector.muted > 0 ? R.string.AiSummaryOnlyMuted : R.string.AiSummaryNoUnread;
            BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(message)).show();
            return;
        }
        var job = new Job(fragment, collector.sources, title, KIND_DIGEST, collector.skipped);
        // many chats leave the device at once, so a stray tap must not be enough
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSummary))
                .setMessage(LocaleController.formatString(R.string.AiSummaryConfirm, collector.sources.size(), AiClient.getDestination()))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiSummarySend), (dialog, which) -> job.start())
                .create());
    }

    private static int getDigestLimit() {
        return Math.max(1, Math.min(DIGEST_MESSAGES_PER_CHAT, NekoConfig.aiSummaryMaxMessages));
    }

    /** Picks the chats and forum topics with unread messages out of a list of dialogs. */
    private static class Collector {
        final MessagesController controller;
        final ArrayList<Source> sources = new ArrayList<>();
        final HashSet<Long> seen = new HashSet<>();
        final int perChat = getDigestLimit();
        // chats left out because they are muted
        int muted;
        // chats left out because there are too many
        boolean skipped;

        Collector(MessagesController controller) {
            this.controller = controller;
        }

        void add(TLRPC.Dialog dialog) {
            if (dialog == null || dialog instanceof TLRPC.TL_dialogFolder || dialog instanceof TLRPC.TL_dialogCommunity || dialog instanceof DialogsActivity.DialogsHeader) {
                return;
            }
            // a custom folder lists a collapsed community next to its chats
            if (!canSummarize(dialog.id) || !seen.add(dialog.id)) {
                return;
            }
            String title = getDialogTitle(controller, dialog.id);
            var topics = getUnreadTopics(controller, dialog.id);
            if (topics != null) {
                // the unread counter and the read position of a forum dialog do not follow its topics
                for (var topic : topics) {
                    if (accept(dialog.id, topic.topicId)) {
                        sources.add(new Source(dialog.id, topic.topicId, title + " / " + topic.title, "forum topic", topic.readMaxId, Math.min(perChat, topic.unreadCount), topic.unreadCount, true));
                    }
                }
                return;
            }
            if (dialog.unread_count > 0 && accept(dialog.id, 0)) {
                sources.add(new Source(dialog.id, 0, title, getDialogType(controller, dialog.id), getReadInboxMaxId(controller, dialog), Math.min(perChat, dialog.unread_count), dialog.unread_count, true));
            }
        }

        private boolean accept(long dialogId, long topicId) {
            if (NekoConfig.aiSummarySkipMuted && controller.isDialogMuted(dialogId, topicId)) {
                muted++;
                return false;
            }
            if (sources.size() >= DIGEST_MAX_CHATS) {
                skipped = true;
                return false;
            }
            return true;
        }
    }

    private static boolean checkReady(BaseFragment fragment) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return false;
        }
        if (AiClient.isConfigured()) {
            return true;
        }
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSummary))
                .setMessage(LocaleController.getString(R.string.AiSummaryNotConfigured))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.Settings), (dialog, which) -> fragment.presentFragment(new NekoAiSettingsActivity()))
                .create());
        return false;
    }

    private static String getDialogTitle(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            var user = controller.getUser(dialogId);
            return user == null ? "" : UserObject.getUserName(user);
        }
        var chat = controller.getChat(-dialogId);
        return chat == null || chat.title == null ? "" : chat.title;
    }

    private static String getDialogType(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            var user = controller.getUser(dialogId);
            return user != null && user.bot ? "bot" : "private chat";
        }
        return ChatObject.isChannelAndNotMegaGroup(controller.getChat(-dialogId)) ? "channel" : "group";
    }

    private static class Job {
        private final BaseFragment fragment;
        private final int account;
        private final ArrayList<Source> sources;
        private final CharSequence title;
        private final int kind;
        private final boolean skippedChats;

        private SummaryBottomSheet sheet;
        private int generation;
        private int sourceIndex;
        private int requestToken;
        private AiClient.Task aiTask;
        // chats of a digest that could not be loaded
        private int failedSources;
        private String lastError;

        // the last prompt: a failed AI request is repeated without loading the messages again
        private String systemPrompt;
        private String userPrompt;
        private int promptMessages;
        private String note;

        Job(BaseFragment fragment, ArrayList<Source> sources, CharSequence title, int kind, boolean skippedChats) {
            this.fragment = fragment;
            this.account = fragment.getCurrentAccount();
            this.sources = sources;
            this.title = title;
            this.kind = kind;
            this.skippedChats = skippedChats;
        }

        void start() {
            var context = fragment.getParentActivity();
            if (context == null) {
                return;
            }
            sheet = new SummaryBottomSheet(context, fragment.getResourceProvider(), title);
            sheet.setOnDismissListener((Runnable) this::cancel);
            var controller = MessagesController.getInstance(account);
            for (var source : sources) {
                if (controller.isPeerNoForwards(source.dialogId)) {
                    sheet.setNoforwards(true);
                    break;
                }
            }
            // not shown while the screen is still opening: nobody would see the result
            if (fragment.showDialog(sheet) == null) {
                return;
            }
            run();
        }

        private void run() {
            cancel();
            sourceIndex = 0;
            failedSources = 0;
            lastError = null;
            for (var source : sources) {
                source.entries.clear();
                source.loaded = 0;
                source.chars = 0;
                source.cut = false;
            }
            sheet.showLoading(LocaleController.getString(R.string.AiSummaryLoadingMessages));
            fetchNextSource();
        }

        private void cancel() {
            // callbacks of the previous run compare their generation and drop out
            generation++;
            if (requestToken != 0) {
                ConnectionsManager.getInstance(account).cancelRequest(requestToken, true);
                requestToken = 0;
            }
            if (aiTask != null) {
                aiTask.cancel();
                aiTask = null;
            }
        }

        private void fetchNextSource() {
            if (sourceIndex >= sources.size()) {
                summarize();
                return;
            }
            fetchPage(sources.get(sourceIndex), 0);
        }

        private void finishSource() {
            sourceIndex++;
            fetchNextSource();
        }

        private void fetchPage(Source source, int offsetId) {
            var controller = MessagesController.getInstance(account);
            var peer = controller.getInputPeer(source.dialogId);
            int limit = Math.min(PAGE_SIZE, source.limit - source.loaded);
            if (peer == null || limit <= 0) {
                finishSource();
                return;
            }
            TLObject request;
            if (source.topicId != 0) {
                var req = new TLRPC.TL_messages_getReplies();
                req.peer = peer;
                req.msg_id = (int) source.topicId;
                req.offset_id = offsetId;
                req.limit = limit;
                req.min_id = source.minId;
                request = req;
            } else {
                var req = new TLRPC.TL_messages_getHistory();
                req.peer = peer;
                req.offset_id = offsetId;
                req.limit = limit;
                req.min_id = source.minId;
                request = req;
            }
            int currentGeneration = generation;
            int minId = source.minId;
            requestToken = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> {
                var page = new Page();
                if (response instanceof TLRPC.messages_Messages res) {
                    try {
                        parsePage(source.dialogId, minId, res, page);
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (currentGeneration != generation) {
                        return;
                    }
                    requestToken = 0;
                    if (error != null) {
                        if (kind == KIND_CHAT) {
                            fail(error.text, this::run);
                        } else {
                            // one inaccessible chat must not break the whole digest
                            failedSources++;
                            lastError = error.text;
                            finishSource();
                        }
                        return;
                    }
                    if (page.noforwards) {
                        sheet.setNoforwards(true);
                    }
                    source.entries.addAll(page.entries);
                    source.loaded += page.received;
                    source.chars += page.chars;
                    // the server has older unread messages; a page can be shorter than requested before the end
                    boolean hasMore = page.received > 0 && page.lowestId != Integer.MAX_VALUE && page.lowestId > source.minId + 1
                            && (page.received >= limit || source.loaded < source.total);
                    if (hasMore && source.loaded < source.limit && source.chars < SummaryPrompt.MAX_PROMPT_CHARS) {
                        fetchPage(source, page.lowestId);
                    } else if (kind == KIND_CHAT && source.entries.isEmpty() && !source.recentFallback) {
                        // nothing unread: summarize the latest messages instead
                        source.recentFallback = true;
                        source.minId = 0;
                        source.limit = Math.max(1, Math.min(RECENT_FALLBACK_MESSAGES, NekoConfig.aiSummaryMaxMessages));
                        source.loaded = 0;
                        source.chars = 0;
                        fetchPage(source, 0);
                    } else {
                        // a limit that is the number of unread messages is expected to be reached
                        source.cut = hasMore && (!source.limitIsCount || source.loaded < source.limit);
                        finishSource();
                    }
                });
            });
        }

        /** Runs on the network thread. */
        private void parsePage(long dialogId, int minId, TLRPC.messages_Messages res, Page page) {
            var users = new HashMap<Long, TLRPC.User>();
            for (var user : res.users) {
                users.put(user.id, user);
            }
            var chats = new HashMap<Long, TLRPC.Chat>();
            for (var chat : res.chats) {
                chats.put(chat.id, chat);
            }
            var controller = MessagesController.getInstance(account);
            page.received = res.messages.size();
            long lastAlbumId = 0;
            for (var message : res.messages) {
                if (message == null || message instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                page.lowestId = Math.min(page.lowestId, message.id);
                if (message.id <= minId) {
                    continue;
                }
                var messageObject = new MessageObject(account, message, users, chats, false, false);
                if (messageObject.shouldBlockMessage()) {
                    // hidden in the chat by "ignore blocked users"
                    continue;
                }
                page.noforwards |= message.noforwards;
                boolean service = message instanceof TLRPC.TL_messageService;
                boolean hasMedia = !service && message.media != null && !(message.media instanceof TLRPC.TL_messageMediaEmpty) && !(message.media instanceof TLRPC.TL_messageMediaWebPage);
                // the caption of self-destructing media is not shown before it is opened
                String text = message.message == null || hasMedia && message.media.ttl_seconds != 0 ? "" : message.message.trim();
                CharSequence described = messageObject.messageText;
                String body;
                if (service) {
                    if (TextUtils.isEmpty(described)) {
                        continue;
                    }
                    body = described.toString();
                } else if (hasMedia) {
                    if (text.isEmpty() && message.grouped_id != 0) {
                        // one line for an album
                        if (message.grouped_id == lastAlbumId) {
                            continue;
                        }
                        lastAlbumId = message.grouped_id;
                    }
                    String media = TextUtils.isEmpty(described) || TextUtils.equals(described, text) ? "media" : described.toString();
                    body = "[" + media + "]" + (text.isEmpty() ? "" : " " + text);
                } else {
                    body = text;
                }
                if (body.isEmpty()) {
                    continue;
                }
                if (message.fwd_from != null) {
                    body = "[forwarded] " + body;
                }
                var entry = new SummaryPrompt.Entry();
                entry.id = message.id;
                entry.date = message.date;
                entry.replyToId = getReplyToId(message);
                entry.sender = getSenderName(controller, dialogId, message, users, chats);
                entry.body = body;
                entry.service = service;
                page.entries.add(entry);
                page.chars += Math.min(body.length(), SummaryPrompt.MAX_MESSAGE_CHARS) + entry.sender.length() + 12;
            }
        }

        private int getReplyToId(TLRPC.Message message) {
            var reply = message.reply_to;
            if (reply == null || reply.reply_to_peer_id != null) {
                // an id from another chat can match a message of this one
                return 0;
            }
            if (reply.forum_topic && (reply.reply_to_top_id == 0 || reply.reply_to_top_id == reply.reply_to_msg_id)) {
                // every message of a forum topic points at the topic, that is not a reply
                return 0;
            }
            return reply.reply_to_msg_id;
        }

        private String getSenderName(MessagesController controller, long dialogId, TLRPC.Message message, HashMap<Long, TLRPC.User> users, HashMap<Long, TLRPC.Chat> chats) {
            long fromId = MessageObject.getFromChatId(message);
            if (fromId == 0) {
                fromId = message.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
            }
            String name = null;
            if (fromId > 0) {
                var user = users.get(fromId);
                if (user == null) {
                    user = controller.getUser(fromId);
                }
                if (user != null) {
                    name = UserObject.getUserName(user);
                }
            } else {
                var chat = chats.get(-fromId);
                if (chat == null) {
                    chat = controller.getChat(-fromId);
                }
                if (chat != null) {
                    name = chat.title;
                }
            }
            return TextUtils.isEmpty(name) ? "Unknown" : name;
        }

        private void summarize() {
            var chats = new ArrayList<SummaryPrompt.Chat>();
            boolean truncated = skippedChats;
            boolean recent = false;
            for (var source : sources) {
                if (source.entries.isEmpty()) {
                    continue;
                }
                recent |= source.recentFallback;
                // more unread messages than the limits allow
                truncated |= !source.recentFallback && (source.cut || source.total > source.limit);
                chats.add(new SummaryPrompt.Chat(source.title, source.type, source.entries));
            }
            if (chats.isEmpty()) {
                if (failedSources > 0) {
                    fail(lastError, this::run);
                } else {
                    sheet.showMessage(LocaleController.getString(R.string.AiSummaryNoUnread));
                }
                return;
            }
            var prompt = SummaryPrompt.build(chats, TimeZone.getDefault());
            truncated |= prompt.truncated;

            sheet.setSubtitle(switch (kind) {
                case KIND_DIGEST -> LocaleController.formatString(R.string.AiSummaryDigestInfo, title, prompt.chats, prompt.messages);
                case KIND_TOPICS -> LocaleController.formatString(R.string.AiSummaryTopicsInfo, title, prompt.chats, prompt.messages);
                default -> LocaleController.formatString(recent ? R.string.AiSummaryRecentInfo : R.string.AiSummaryChatInfo, title, prompt.messages);
            });

            var locale = LocaleController.getInstance().getCurrentLocale();
            String language = locale == null ? "English" : locale.getDisplayLanguage(Locale.ENGLISH);
            var self = UserConfig.getInstance(account).getCurrentUser();
            systemPrompt = SummaryPrompt.system(language, self == null ? "" : UserObject.getUserName(self), kind != KIND_CHAT, NekoConfig.aiSummaryInstructions);
            userPrompt = prompt.text;
            promptMessages = prompt.messages;
            note = truncated ? LocaleController.getString(R.string.AiSummaryTruncated) : null;
            if (failedSources > 0) {
                String partial = LocaleController.getString(R.string.AiSummaryPartial);
                note = note == null ? partial : note + "\n" + partial;
            }
            for (var source : sources) {
                source.entries.clear();
            }
            requestSummary();
        }

        private void requestSummary() {
            cancel();
            String key = account + "|" + AiClient.getConfigKey() + "|" + Utilities.SHA256(systemPrompt + "\n" + userPrompt);
            if (key.equals(cachedKey) && SystemClock.elapsedRealtime() - cachedTime < RESULT_CACHE_MS) {
                sheet.showResult(cachedText, note);
                return;
            }
            sheet.showLoading(LocaleController.formatString(R.string.AiSummarySummarizing, promptMessages));
            int currentGeneration = generation;
            aiTask = AiClient.complete(systemPrompt, userPrompt, (answer, error) -> {
                if (currentGeneration != generation) {
                    return;
                }
                aiTask = null;
                if (error != null || answer == null) {
                    fail(error == null ? null : error.getLocalizedMessage(), this::requestSummary);
                } else if (answer.getCut()) {
                    // not cached: asking again can give the whole answer
                    String cut = LocaleController.getString(R.string.AiSummaryCut);
                    sheet.showResult(answer.getText(), note == null ? cut : note + "\n" + cut);
                } else {
                    cachedKey = key;
                    cachedText = answer.getText();
                    cachedTime = SystemClock.elapsedRealtime();
                    sheet.showResult(cachedText, note);
                }
            });
        }

        private void fail(String message, Runnable retry) {
            if (TextUtils.isEmpty(message)) {
                message = LocaleController.getString(R.string.ErrorOccurred);
            }
            sheet.showError(message, retry);
        }
    }
}

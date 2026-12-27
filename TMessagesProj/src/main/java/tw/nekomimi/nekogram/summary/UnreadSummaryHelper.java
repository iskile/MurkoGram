package tw.nekomimi.nekogram.summary;

import android.os.Bundle;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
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
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.Forum.ForumUtilities;
import org.telegram.ui.Components.TypefaceSpan;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.settings.NekoAiSettingsActivity;

/**
 * Loads the unread messages of one chat or of a list of chats from the server
 * (nothing is marked as read) and asks the models chosen for these types of chats to summarize them.
 * A model gets only the chats of its own types: what is kept on the device never goes to a provider.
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

    // a small model mixes up the chats when there are many of them in one prompt
    private static final int DEVICE_CHATS_PER_PROMPT = 8;
    // how many questions of a summary are asked again in halves: AICore limits the number of questions
    private static final int MAX_HALVED = 8;
    // the marks of the turns that the model's template adds
    private static final int PROMPT_TEMPLATE_TOKENS = 100;
    private static final int MIN_PROMPT_TOKENS = 500;
    // how often a text that is too long for the model is made shorter
    private static final int MAX_SHORTENED = 3;

    // a finished summary is opened again instead of a new one, so that the way to a message and back costs nothing
    private static final int MAX_KEPT = 20;
    private static final long KEEP_MS = 24 * 60 * 60 * 1000L;
    // until the screen that the user comes back to can show it
    private static final int RETURN_TRIES = 10;
    private static final int RETURN_DELAY_MS = 150;
    // how long after the end of a summary another screen can open because of it
    private static final int LEAVE_TRIES = 10;
    private static final int LEAVE_DELAY_MS = 200;

    private static final Map<String, Job> kept = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, Job> eldest) {
            return size() > MAX_KEPT;
        }
    };

    /** The screen that a summary belongs to: it knows what is unread there. */
    public interface Starter {
        /**
         * Makes a new summary.
         *
         * @param afterId only of the messages after this one, 0 for all the unread ones
         * @param again   the user wants another one of the same messages
         */
        void start(int afterId, boolean again);
    }

    private record CachedAnswer(String text, long time) {
    }

    // an answer for every prompt of a digest: after a failure of one model the others are not asked again
    private static final Map<String, CachedAnswer> cache = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Entry<String, CachedAnswer> eldest) {
            return size() > DIGEST_MAX_CHATS;
        }
    };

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
        // of one portion
        final int maxMessages;
        // only newer messages are unread, 0 if unknown
        int minId;
        int limit;
        // number of unread messages, 0 if unknown
        final int total;
        final AiClient.Target target;
        // the limit comes from the number of unread messages, not from the settings
        final boolean limitIsCount;
        boolean recentFallback;

        // the portion starts below this message, 0 for the newest one
        int offsetId;
        // unread messages in the summaries that are already shown, as Telegram counts them
        int counted;
        // nothing is left for another portion
        boolean done;

        // this portion: messages received from the server, including the ones without text
        int loaded;
        int chars;
        int lowestId;
        // the newest message of all the portions, 0 if unknown
        int newestId;
        // incoming ones, the user's own messages are not unread
        final ArrayList<Integer> ids = new ArrayList<>();
        // the server has older unread messages
        boolean hasMore;
        // what of it got into the prompt: down to this message, so many, and whether something is left
        int boundary;
        int count;
        boolean older;
        final ArrayList<SummaryPrompt.Entry> entries = new ArrayList<>();

        Source(AiClient.Target target, long dialogId, long topicId, String title, String type, int minId, int limit, int total, boolean limitIsCount) {
            this.target = target;
            this.dialogId = dialogId;
            this.topicId = topicId;
            this.title = title;
            this.type = type;
            this.minId = Math.max(0, minId);
            this.maxMessages = Math.max(1, limit);
            this.limit = maxMessages;
            this.total = Math.max(0, total);
            this.limitIsCount = limitIsCount;
        }

        void startPortion() {
            limit = limitIsCount ? Math.max(1, Math.min(maxMessages, total - counted)) : maxMessages;
            loaded = 0;
            chars = 0;
            lowestId = Integer.MAX_VALUE;
            hasMore = false;
            boundary = 0;
            count = 0;
            older = false;
            ids.clear();
            entries.clear();
        }
    }

    private static class Page {
        final ArrayList<SummaryPrompt.Entry> entries = new ArrayList<>();
        final ArrayList<Integer> ids = new ArrayList<>();
        int received;
        int lowestId = Integer.MAX_VALUE;
        int newestId;
        int chars;
        boolean noforwards;
    }

    /** A screen that shows a summary again when the user comes back to it. */
    public interface ReturnHost {
        /** @param onReturn runs once, the next time the screen is resumed */
        void setOnReturn(Runnable onReturn);
    }

    /** Secret chats have no server history and are never sent to an AI provider. */
    public static boolean canSummarize(long dialogId) {
        return dialogId != 0 && !DialogObject.isEncryptedDialog(dialogId) && !DialogObject.isFolderDialogId(dialogId);
    }

    private static String getKey(int account, String key) {
        // another user can log in on the place of this one
        return UserConfig.getInstance(account).getClientUserId() + "|" + getLanguage() + "|" + key;
    }

    /** English name of the language of the summaries. */
    private static String getLanguage() {
        String code = NekoConfig.aiSummaryLanguage.isEmpty() ? NekoConfig.translationTarget : NekoConfig.aiSummaryLanguage;
        if (!TextUtils.isEmpty(code) && !"app".equals(code)) {
            // with the country or the script: they tell apart the kinds of Portuguese and Chinese
            return Locale.forLanguageTag(code.replace('_', '-')).getDisplayName(Locale.ENGLISH);
        }
        var locale = LocaleController.getInstance().getCurrentLocale();
        return locale == null ? "English" : locale.getDisplayLanguage(Locale.ENGLISH);
    }

    private static String getChatKey(long dialogId, long topicId) {
        return "chat|" + dialogId + "|" + topicId;
    }

    private static Job getKept(int account, String key) {
        var job = kept.get(getKey(account, key));
        if (job != null && SystemClock.elapsedRealtime() - job.finishedAt >= KEEP_MS) {
            kept.remove(getKey(account, key));
            return null;
        }
        return job;
    }

    /** There is a summary that {@link #openChat} shows without asking a model. */
    public static boolean hasSummary(int account, long dialogId, long topicId) {
        return getKept(account, getChatKey(dialogId, topicId)) != null;
    }

    /** Shows the last summary of the chat as it was left, or makes the first one. */
    public static void openChat(BaseFragment fragment, long dialogId, long topicId, Starter starter) {
        open(fragment, getChatKey(dialogId, topicId), starter);
    }

    /** @param list tells apart the lists of chats */
    public static void openDialogs(BaseFragment fragment, String list, Starter starter) {
        open(fragment, "list|" + list, starter);
    }

    private static void open(BaseFragment fragment, String key, Starter starter) {
        if (!isShown(fragment)) {
            return;
        }
        var job = getKept(fragment.getCurrentAccount(), key);
        if (job == null) {
            starter.start(0, false);
        } else {
            job.reopen(fragment, starter);
        }
    }

    /**
     * The window was closed after a tap on a link or on a message of another chat. If that opens another screen, the
     * summary is shown again when the user is back.
     */
    private static void watchLeaving(BaseFragment fragment, Job job, Starter starter, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!isShown(fragment) || job.fragment != null || fragment.getVisibleDialog() != null || !LaunchActivity.isResumed) {
                return;
            }
            if (fragment.isPaused()) {
                ((ReturnHost) fragment).setOnReturn(() -> returnTo(fragment, job, starter, RETURN_TRIES));
            } else if (tries > 1) {
                watchLeaving(fragment, job, starter, tries - 1);
            }
        }, LEAVE_DELAY_MS);
    }

    /** The user is back from a screen that the summary has opened. */
    private static void returnTo(BaseFragment fragment, Job job, Starter starter, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!isShown(fragment) || fragment.isPaused() || fragment.getVisibleDialog() != null || job.fragment != null) {
                return;
            }
            // not shown before the end of the transition
            if (!job.reopen(fragment, starter) && tries > 1) {
                returnTo(fragment, job, starter, tries - 1);
            }
        }, RETURN_DELAY_MS);
    }

    /** The id of the newest message of a chat or topic, 0 if it is unknown or from the user. */
    private static int getTopIncomingId(MessagesController controller, long dialogId, long topicId) {
        if (topicId != 0) {
            var topic = controller.getTopicsController().findTopic(-dialogId, topicId);
            return topic == null || topic.topMessage != null && topic.topMessage.out ? 0 : topic.top_message;
        }
        var dialog = controller.dialogs_dict.get(dialogId);
        if (dialog == null) {
            return 0;
        }
        var messages = controller.dialogMessage.get(dialogId);
        if (messages != null) {
            for (var message : messages) {
                if (message != null && message.isOut()) {
                    return 0;
                }
            }
        }
        return dialog.top_message;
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
     * @param again       see {@link Starter#start}
     */
    public static void summarizeChat(BaseFragment fragment, long dialogId, long topicId, CharSequence title, int minId, int unreadCount, Starter starter, boolean again) {
        if (!isShown(fragment) || !canSummarize(dialogId)) {
            return;
        }
        var controller = fragment.getMessagesController();
        var target = getTarget(controller, dialogId);
        if (!checkReady(fragment, target)) {
            return;
        }
        String name = title == null ? "" : title.toString();
        String type = topicId != 0 ? "forum topic" : getDialogType(controller, dialogId);
        int limit = SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume];
        Source source;
        if (minId > 0) {
            source = new Source(target, dialogId, topicId, name, type, minId, limit, unreadCount, false);
        } else if (unreadCount > 0) {
            // the read position is not known, but the unread messages are the newest ones
            source = new Source(target, dialogId, topicId, name, type, 0, limit, unreadCount, true);
        } else {
            source = new Source(target, dialogId, topicId, name, type, 0, Math.min(limit, RECENT_FALLBACK_MESSAGES), 0, false);
            source.recentFallback = true;
        }
        var sources = new ArrayList<Source>();
        sources.add(source);
        new Job(fragment, getChatKey(dialogId, topicId), sources, title, KIND_CHAT, false).start(starter, again);
    }

    /**
     * The "all topics" view of a forum: every topic has its own unread messages.
     *
     * @param opened the unread topics at the moment the chat was opened
     * @return false if no topic has unread messages
     */
    public static boolean summarizeTopics(BaseFragment fragment, long dialogId, CharSequence title, List<TopicStart> opened, Starter starter, boolean again) {
        if (!isShown(fragment) || !canSummarize(dialogId)) {
            return true;
        }
        var target = getTarget(fragment.getMessagesController(), dialogId);
        if (!checkReady(fragment, target)) {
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
                sources.add(new Source(target, dialogId, topic.topicId, name + " / " + topic.title, "forum topic", topic.readMaxId, DIGEST_MESSAGES_PER_CHAT, topic.unreadCount, false));
            } else {
                sources.add(new Source(target, dialogId, topic.topicId, name + " / " + topic.title, "forum topic", 0, DIGEST_MESSAGES_PER_CHAT, topic.unreadCount, true));
            }
        }
        new Job(fragment, getChatKey(dialogId, 0), sources, title, KIND_TOPICS, skipped).start(starter, again);
        return true;
    }

    public static void summarizeDialogs(BaseFragment fragment, String list, List<TLRPC.Dialog> dialogs, CharSequence title, Starter starter, boolean again) {
        if (!isShown(fragment)) {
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
        // chats by the place their text goes to
        var destinations = new LinkedHashMap<String, Integer>();
        int onDevice = 0;
        for (var source : collector.sources) {
            if (!checkReady(fragment, source.target)) {
                return;
            }
            if (source.target.isDevice) {
                onDevice++;
            } else {
                destinations.merge(source.target.getDestination(), 1, Integer::sum);
            }
        }
        var job = new Job(fragment, "list|" + list, collector.sources, title, KIND_DIGEST, collector.skipped);
        if (destinations.isEmpty()) {
            job.start(starter, again);
            return;
        }
        var message = new StringBuilder();
        for (var destination : destinations.entrySet()) {
            message.append(LocaleController.formatString(R.string.AiSummaryConfirm, destination.getValue(), destination.getKey())).append("\n\n");
        }
        if (onDevice > 0) {
            message.append(LocaleController.formatString(R.string.AiSummaryConfirmDevice, onDevice));
        }
        // many chats leave the device at once, so a stray tap must not be enough
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSummary))
                .setMessage(message.toString().trim())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiSummarySend), (dialog, which) -> job.start(starter, again))
                .create());
    }

    /** Picks the chats and forum topics with unread messages out of a list of dialogs. */
    private static class Collector {
        final MessagesController controller;
        final ArrayList<Source> sources = new ArrayList<>();
        final HashSet<Long> seen = new HashSet<>();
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
            var target = getTarget(controller, dialog.id);
            var topics = getUnreadTopics(controller, dialog.id);
            if (topics != null) {
                // the unread counter and the read position of a forum dialog do not follow its topics
                for (var topic : topics) {
                    if (accept(dialog.id, topic.topicId)) {
                        sources.add(new Source(target, dialog.id, topic.topicId, title + " / " + topic.title, "forum topic", topic.readMaxId, DIGEST_MESSAGES_PER_CHAT, topic.unreadCount, true));
                    }
                }
                return;
            }
            if (dialog.unread_count > 0 && accept(dialog.id, 0)) {
                sources.add(new Source(target, dialog.id, 0, title, getDialogType(controller, dialog.id), getReadInboxMaxId(controller, dialog), DIGEST_MESSAGES_PER_CHAT, dialog.unread_count, true));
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

    private static boolean isShown(BaseFragment fragment) {
        return fragment != null && fragment.getParentActivity() != null;
    }

    private static boolean checkReady(BaseFragment fragment, AiClient.Target target) {
        if (target.isReady()) {
            return true;
        }
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSummary))
                .setMessage(target.getNotReadyText())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.Settings), (dialog, which) -> fragment.presentFragment(new NekoAiSettingsActivity()))
                .create());
        return false;
    }

    /** The model for the type of this chat. Bots, Saved Messages and private messages to a channel count as private chats. */
    private static AiClient.Target getTarget(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            return AiClient.getTarget(NekoConfig.AI_CHATS_PRIVATE);
        }
        var chat = controller.getChat(-dialogId);
        if (ChatObject.isMonoForum(chat)) {
            return AiClient.getTarget(NekoConfig.AI_CHATS_PRIVATE);
        }
        return AiClient.getTarget(ChatObject.isChannelAndNotMegaGroup(chat) ? NekoConfig.AI_CHATS_CHANNELS : NekoConfig.AI_CHATS_GROUPS);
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

    /** One question to one model. */
    private static class Part {
        final AiClient.Target target;
        final String system;
        // null when it is not needed any more
        String user;
        final SummaryPrompt.Result prompt;
        private final String told;
        // what the prompt was made of, null when it is not needed any more
        private List<SummaryPrompt.Chat> chats;
        // the model whose content filter has not let these messages through
        AiClient.Target blockedBy;
        String answer;
        boolean cut;

        Part(AiClient.Target target, String system, String told, SummaryPrompt.Result prompt, List<SummaryPrompt.Chat> chats) {
            this.target = target;
            this.system = system;
            this.told = told;
            this.user = told + prompt.text;
            this.prompt = prompt;
            this.chats = chats;
        }

        /** The same question to another model on the phone, in halves if it is too long for that one. */
        ArrayList<Part> to(AiClient.Target other) {
            int room = getRoom(other);
            var parts = new ArrayList<Part>();
            if (SummaryPrompt.estimateTokens(prompt.text) > room) {
                parts = halve(other, room);
            }
            if (parts.isEmpty()) {
                parts.add(new Part(other, system, told, prompt, chats));
            }
            for (var part : parts) {
                part.blockedBy = target;
            }
            return parts;
        }

        /** Empty if there are too few messages. */
        ArrayList<Part> halve() {
            return halve(target, getRoom(target));
        }

        private int getRoom(AiClient.Target target) {
            return Math.max(MIN_PROMPT_TOKENS, target.getMaxPromptTokens() - SummaryPrompt.estimateTokens(system) - SummaryPrompt.estimateTokens(told) - PROMPT_TEMPLATE_TOKENS);
        }

        private ArrayList<Part> halve(AiClient.Target target, int maxTokens) {
            var limits = new SummaryPrompt.Limits(Integer.MAX_VALUE, maxTokens, DEVICE_CHATS_PER_PROMPT, 1, true);
            var parts = new ArrayList<Part>();
            for (var half : SummaryPrompt.halve(prompt, chats, TimeZone.getDefault(), limits)) {
                parts.add(new Part(target, system, told, half, chats));
            }
            return parts;
        }

        void release() {
            user = null;
            chats = null;
            prompt.text = null;
        }
    }

    /** The summary of the newest messages, or of the next older ones after a tap on the button. */
    private static class Portion {
        // the chats by the model that gets them
        final LinkedHashMap<String, ArrayList<Source>> groups = new LinkedHashMap<>();
        final ArrayList<Part> parts = new ArrayList<>();
        // the time of the oldest and of the newest message
        int from;
        int to;
        int count;
    }

    private static class Job {
        // null while the summary is kept without a window
        private BaseFragment fragment;
        private Starter starter;
        private final int account;
        private final String key;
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

        private final ArrayList<Portion> shown = new ArrayList<>();
        // a failed AI request is repeated without loading the messages again
        private Portion portion;
        private boolean recent;
        private String selfName = "";
        private String partError;
        // the limit of the ChatGPT plan is used up
        private boolean planLimit;
        // told by a note of its own if there is anything else to show
        private String blockedError;
        // how often a model has refused the text as too long, for this portion
        private final HashMap<String, Integer> shortened = new HashMap<>();
        // more questions than planned because of a content filter, for this portion
        private int halved;
        // its limit can be saved in the settings
        private AiClient.Target limited;
        // models that take no more questions for now
        private final HashSet<String> refused = new HashSet<>();
        private String subtitle = "";
        private String note = "";
        // answers from before this moment are not taken from the cache
        private long notBefore;
        private long finishedAt;
        // what the kept summary shows: an unfinished portion has changed the others already
        private String shownSubtitle = "";
        private String shownNote = "";
        private int shownScroll;
        private int madeAt;
        private boolean noforwards;
        // the window closes to show a message in another chat
        private boolean leaves;

        Job(BaseFragment fragment, String key, ArrayList<Source> sources, CharSequence title, int kind, boolean skippedChats) {
            this.fragment = fragment;
            this.account = fragment.getCurrentAccount();
            this.key = key;
            this.sources = sources;
            this.title = title;
            this.kind = kind;
            this.skippedChats = skippedChats;
        }

        void start(Starter starter, boolean again) {
            this.starter = starter;
            notBefore = again ? SystemClock.elapsedRealtime() : 0;
            var controller = MessagesController.getInstance(account);
            for (var source : sources) {
                noforwards |= controller.isPeerNoForwards(source.dialogId);
            }
            // not shown while the screen is still opening: nobody would see the result
            if (show()) {
                run();
            }
        }

        /** Shows the finished summary as it was left. */
        boolean reopen(BaseFragment fragment, Starter starter) {
            dismiss();
            this.fragment = fragment;
            this.starter = starter;
            subtitle = shownSubtitle;
            note = shownNote;
            int scroll = shownScroll;
            if (!show()) {
                return false;
            }
            sheet.setSubtitle(subtitle);
            present(null, null, -1);
            if (scroll > 0) {
                sheet.setTextScroll(scroll);
            }
            return true;
        }

        private boolean show() {
            var context = fragment.getParentActivity();
            if (context != null) {
                var created = new SummaryBottomSheet(context, fragment.getResourceProvider(), title);
                created.setOnDismissListener((Runnable) () -> close(created));
                created.setNoforwards(noforwards);
                created.setOnAgain(() -> restart(0));
                sheet = created;
                if (fragment.showDialog(created) != null) {
                    return true;
                }
            }
            sheet = null;
            fragment = null;
            starter = null;
            return false;
        }

        /** The window is closed; a kept summary must not hold the screen. */
        private void close(SummaryBottomSheet closed) {
            if (sheet != closed) {
                return;
            }
            cancel();
            shownScroll = sheet.getTextScroll();
            if (finishedAt > 0 && (leaves || sheet.isLinkOpened()) && fragment instanceof ReturnHost) {
                watchLeaving(fragment, this, starter, LEAVE_TRIES);
            }
            leaves = false;
            var chat = fragment instanceof ChatActivity activity ? activity : null;
            sheet = null;
            fragment = null;
            starter = null;
            if (chat != null) {
                chat.updateUnreadSummaryButton(true);
            }
        }

        private void dismiss() {
            if (sheet != null) {
                var closed = sheet;
                closed.dismiss();
                // does nothing if the listener has done it
                close(closed);
            }
        }

        private void restart(int afterId) {
            var current = starter;
            dismiss();
            if (current != null) {
                current.start(afterId, afterId == 0);
            }
        }

        /** The newest message in the summary if there are newer ones in the chat, 0 if not. */
        private int getNewestIfOutdated() {
            if (kind != KIND_CHAT) {
                return 0;
            }
            var source = sources.get(0);
            return source.newestId > 0 && getTopIncomingId(MessagesController.getInstance(account), source.dialogId, source.topicId) > source.newestId ? source.newestId : 0;
        }

        /** From the beginning. */
        private void run() {
            shown.clear();
            failedSources = 0;
            recent = false;
            for (var source : sources) {
                source.offsetId = 0;
                source.counted = 0;
                source.done = false;
            }
            loadPortion();
        }

        private void loadPortion() {
            cancel();
            sourceIndex = 0;
            lastError = null;
            for (var source : sources) {
                source.startPortion();
            }
            showProgress(LocaleController.getString(R.string.AiSummaryLoadingMessages));
            fetchNextSource();
        }

        private void showProgress(String status) {
            if (shown.isEmpty()) {
                sheet.showLoading(status);
            } else {
                sheet.showMoreLoading(status);
            }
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
            while (sourceIndex < sources.size() && sources.get(sourceIndex).done) {
                sourceIndex++;
            }
            if (sourceIndex >= sources.size()) {
                summarize();
                return;
            }
            fetchPage(sources.get(sourceIndex), sources.get(sourceIndex).offsetId);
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
            boolean countOwn = source.recentFallback;
            requestToken = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> {
                var page = new Page();
                if (response instanceof TLRPC.messages_Messages res) {
                    try {
                        parsePage(source, minId, countOwn, res, page);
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
                            fail(error.text, this::loadPortion);
                        } else {
                            // one inaccessible chat must not break the whole digest
                            failedSources++;
                            source.startPortion();
                            source.done = true;
                            lastError = error.text;
                            finishSource();
                        }
                        return;
                    }
                    if (page.noforwards) {
                        noforwards = true;
                        sheet.setNoforwards(true);
                    }
                    source.newestId = Math.max(source.newestId, page.newestId);
                    source.entries.addAll(page.entries);
                    source.loaded += page.received;
                    source.chars += page.chars;
                    source.ids.addAll(page.ids);
                    source.lowestId = Math.min(source.lowestId, page.lowestId);
                    // the server has older unread messages; a page can be shorter than requested before the end
                    boolean hasMore = page.received > 0 && page.lowestId != Integer.MAX_VALUE && page.lowestId > source.minId + 1
                            && (page.received >= limit || source.loaded < source.total);
                    if (hasMore && source.loaded < source.limit && source.chars < getMaxChars(source.target)) {
                        if (kind == KIND_CHAT) {
                            showProgress(LocaleController.getString(R.string.AiSummaryLoadingMessages) + " " + source.loaded);
                        }
                        fetchPage(source, page.lowestId);
                    } else if (kind == KIND_CHAT && source.entries.isEmpty() && !source.recentFallback && shown.isEmpty()) {
                        // nothing unread: summarize the latest messages instead
                        source.recentFallback = true;
                        source.minId = 0;
                        source.startPortion();
                        source.limit = RECENT_FALLBACK_MESSAGES;
                        fetchPage(source, 0);
                    } else {
                        source.hasMore = hasMore && !source.recentFallback;
                        finishSource();
                    }
                });
            });
        }

        /** More than this is not loaded: it would not get into the prompt. */
        private int getMaxChars(AiClient.Target target) {
            int volume = SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume];
            int tokens = target.getMaxPromptTokens();
            if (kind == KIND_CHAT && target.partTokens > 0) {
                tokens = Math.min(tokens, target.partTokens);
            }
            // a token is about three letters of English and less of the other languages
            return tokens == 0 ? volume : (int) Math.min(volume, 3L * tokens * target.maxParts);
        }

        /** Runs on the network thread. */
        private void parsePage(Source source, int minId, boolean countOwn, TLRPC.messages_Messages res, Page page) {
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
            for (var message : res.messages) {
                if (message == null || message instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                page.lowestId = Math.min(page.lowestId, message.id);
                page.newestId = Math.max(page.newestId, message.id);
                if (message.id <= minId) {
                    continue;
                }
                if (!message.out || countOwn) {
                    page.ids.add(message.id);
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
                } else if (message.rich_message != null) {
                    // the usual text field of such a post is empty
                    body = RichMessageText.of(message.rich_message);
                } else if (hasMedia) {
                    String media = TextUtils.isEmpty(described) || TextUtils.equals(described, text) ? "media" : described.toString();
                    body = "[" + media + "]" + (text.isEmpty() ? "" : " " + text);
                } else {
                    body = text;
                }
                if (body.isEmpty()) {
                    // a kind of message this code does not know: at least what the list of chats shows for it
                    body = described == null ? "" : described.toString().trim();
                    if (body.isEmpty()) {
                        continue;
                    }
                }
                if (message.fwd_from != null) {
                    body = "[forwarded] " + body;
                }
                var entry = new SummaryPrompt.Entry();
                entry.id = message.id;
                entry.dialogId = source.dialogId;
                entry.topicId = source.topicId;
                entry.date = message.date;
                entry.replyToId = getReplyToId(message);
                entry.senderId = getSenderId(source.dialogId, message);
                entry.sender = getSenderName(controller, entry.senderId, users, chats);
                entry.own = message.out || entry.senderId == UserConfig.getInstance(account).getClientUserId();
                // set by the server for mentions of the user and for replies to them
                entry.toUser = message.mentioned;
                entry.body = body;
                entry.service = service;
                entry.context = NekoConfig.aiSummarySkipPosts && !service && messageObject.isForwardedChannelPost();
                entry.albumId = message.grouped_id;
                entry.captioned = !text.isEmpty();
                entry.views = message.views;
                entry.forwards = message.forwards;
                entry.reactions = countReactions(message);
                entry.replies = message.replies == null ? 0 : message.replies.replies;
                page.entries.add(entry);
                page.chars += Math.min(body.length(), SummaryPrompt.MAX_MESSAGE_CHARS) + entry.sender.length() + 18;
            }
        }

        private int countReactions(TLRPC.Message message) {
            int count = 0;
            if (message.reactions != null) {
                for (var reaction : message.reactions.results) {
                    // for a paid one it is the number of stars
                    if (!(reaction.reaction instanceof TLRPC.TL_reactionPaid)) {
                        count += reaction.count;
                    }
                }
            }
            return count;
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

        private long getSenderId(long dialogId, TLRPC.Message message) {
            long fromId = MessageObject.getFromChatId(message);
            if (fromId == 0) {
                fromId = message.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
            }
            return fromId;
        }

        private String getSenderName(MessagesController controller, long fromId, HashMap<Long, TLRPC.User> users, HashMap<Long, TLRPC.Chat> chats) {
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
            portion = new Portion();
            shortened.clear();
            halved = 0;
            var self = UserConfig.getInstance(account).getCurrentUser();
            selfName = self == null ? "" : UserObject.getUserName(self);
            for (var source : sources) {
                if (source.entries.isEmpty()) {
                    continue;
                }
                recent |= source.recentFallback;
                var merged = SummaryPrompt.mergeAlbums(source.entries);
                boolean comments = false;
                for (var entry : merged) {
                    comments |= !entry.context && !entry.service;
                }
                if (!comments) {
                    // nobody has commented: better the posts than nothing
                    for (var entry : merged) {
                        entry.context = false;
                    }
                }
                source.entries.clear();
                source.entries.addAll(merged);
                portion.groups.computeIfAbsent(source.target.key, key -> new ArrayList<>()).add(source);
            }
            if (portion.groups.isEmpty()) {
                if (failedSources > 0 && lastError != null) {
                    fail(lastError, shown.isEmpty() ? this::run : this::loadPortion);
                } else if (shown.isEmpty()) {
                    sheet.showMessage(LocaleController.getString(R.string.AiSummaryNoUnread));
                } else {
                    // messages without anything to summarize, or the rest has been deleted
                    updateInfo();
                    finishPortion();
                    if (getMoreText() == null) {
                        addNote(LocaleController.getString(R.string.AiSummaryNoOlder));
                    }
                    present(null, null, -1);
                }
                return;
            }
            for (var group : portion.groups.values()) {
                portion.parts.addAll(buildParts(group));
            }
            updateInfo();
            requestSummary();
        }

        /** The questions to one model about the chats that it gets. */
        private ArrayList<Part> buildParts(ArrayList<Source> group) {
            var target = group.get(0).target;
            var chats = new ArrayList<SummaryPrompt.Chat>();
            boolean personal = false;
            boolean posts = false;
            for (var source : group) {
                personal |= !"channel".equals(source.type);
                chats.add(new SummaryPrompt.Chat(source.title, source.type, source.entries, selfName));
                for (var entry : source.entries) {
                    entry.popular = false;
                    posts |= entry.context;
                }
            }
            String language = getLanguage();
            int maxTokens = target.getMaxPromptTokens();
            String told = getTold(target, maxTokens);
            String system = SummaryPrompt.system(language, selfName, kind != KIND_CHAT, personal, false, posts, !told.isEmpty(), NekoConfig.aiSummaryInstructions);
            String systemMarked = kind != KIND_CHAT ? system : SummaryPrompt.system(language, selfName, false, personal, true, posts, !told.isEmpty(), NekoConfig.aiSummaryInstructions);
            int room = maxTokens == 0 ? 0 : Math.max(MIN_PROMPT_TOKENS, maxTokens - SummaryPrompt.estimateTokens(systemMarked) - SummaryPrompt.estimateTokens(told) - PROMPT_TEMPLATE_TOKENS);
            int partTokens = target.partTokens > 0 ? Math.min(target.partTokens, room) : room;
            var limits = new SummaryPrompt.Limits(SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume], room, partTokens,
                    target.isDevice ? DEVICE_CHATS_PER_PROMPT : DIGEST_MAX_CHATS, kind == KIND_CHAT ? target.maxParts : 1, target.isDevice);
            var prompts = SummaryPrompt.buildAll(chats, TimeZone.getDefault(), limits);
            if (kind == KIND_CHAT) {
                var included = new ArrayList<SummaryPrompt.Entry>();
                for (var prompt : prompts) {
                    included.addAll(prompt.included);
                }
                if (PopularPosts.mark(included, group.get(0).type) > 0) {
                    prompts = SummaryPrompt.buildAll(chats, TimeZone.getDefault(), limits);
                }
            }
            var parts = new ArrayList<Part>();
            for (var prompt : prompts) {
                if (prompt.chats > 0) {
                    parts.add(new Part(target, getPopular(prompt).isEmpty() ? system : systemMarked, told, prompt, chats));
                }
            }
            return parts;
        }

        /** What this model has written about the newer messages. The answer of another one can be about chats that it must not get. */
        private String getTold(AiClient.Target target, int maxTokens) {
            var told = new StringBuilder();
            for (int i = shown.size() - 1; i >= 0; i--) {
                for (var part : shown.get(i).parts) {
                    if (part.answer != null && part.target.key.equals(target.key)) {
                        told.append(MessageMarks.plain(part.answer)).append('\n');
                    }
                }
            }
            String text = target.isDevice ? SummaryPrompt.basicPlane(told.toString()) : told.toString();
            return SummaryPrompt.told(text, maxTokens / 8);
        }

        private static HashSet<Integer> getPopular(SummaryPrompt.Result prompt) {
            var numbers = new HashSet<Integer>();
            for (var entry : prompt.included) {
                if (entry.popular) {
                    numbers.add(entry.number);
                }
            }
            return numbers;
        }

        /** What got into the prompts of this portion, and the texts that tell it. */
        private void updateInfo() {
            var included = new HashSet<SummaryPrompt.Entry>();
            for (var part : portion.parts) {
                included.addAll(part.prompt.included);
            }
            portion.from = Integer.MAX_VALUE;
            portion.to = 0;
            for (var entry : included) {
                portion.from = Math.min(portion.from, entry.date);
                portion.to = Math.max(portion.to, entry.date);
            }
            portion.count = 0;
            int counted = 0;
            int total = 0;
            int chats = 0;
            boolean older = false;
            for (var source : sources) {
                if (!source.done) {
                    int lowest = Integer.MAX_VALUE;
                    boolean left = false;
                    for (var entry : source.entries) {
                        if (included.contains(entry)) {
                            lowest = Math.min(lowest, entry.getFirstId());
                        } else {
                            left = true;
                        }
                    }
                    left &= lowest != Integer.MAX_VALUE;
                    source.boundary = left ? lowest : source.lowestId;
                    source.count = 0;
                    for (int id : source.ids) {
                        if (id >= source.boundary) {
                            source.count++;
                        }
                    }
                    source.older = !source.recentFallback && (left || source.hasMore && !(source.limitIsCount && source.counted + source.count >= source.total));
                    portion.count += source.count;
                }
                int now = source.counted + (source.done ? 0 : source.count);
                counted += now;
                // the counter can be from a moment before the last messages came
                total += Math.max(source.total, now);
                chats += now > 0 ? 1 : 0;
                older |= !source.done && source.older;
            }
            subtitle = switch (kind) {
                case KIND_DIGEST -> LocaleController.formatString(R.string.AiSummaryDigestInfo, title, chats, counted);
                case KIND_TOPICS -> LocaleController.formatString(R.string.AiSummaryTopicsInfo, title, chats, counted);
                default -> recent ? LocaleController.formatString(R.string.AiSummaryRecentInfo, title, counted)
                        : older && total > counted ? LocaleController.formatString(R.string.AiSummaryChatInfoOf, title, counted, total)
                        // everything is processed: the counter of the chat, some of the messages may be deleted
                        : LocaleController.formatString(R.string.AiSummaryChatInfo, title, older ? counted : total);
            };
            if (shown.isEmpty()) {
                // later it changes together with the text
                sheet.setSubtitle(subtitle);
            }

            note = "";
            for (var group : portion.groups.values()) {
                var target = group.get(0).target;
                if (portion.groups.size() > 1) {
                    addNote(LocaleController.formatString(target.isDevice ? R.string.AiSummaryByDeviceChats : R.string.AiSummaryByChats, target.getTitle(), group.size()));
                } else if (target.isDevice) {
                    addNote(LocaleController.formatString(R.string.AiSummaryByDevice, target.getDestination()));
                }
            }
            if (older && portion.to > 0) {
                addNote(kind == KIND_CHAT ? LocaleController.formatString(R.string.AiSummarySince, formatTime(portion.from)) : LocaleController.getString(R.string.AiSummaryTruncated));
            }
            if (skippedChats) {
                addNote(LocaleController.formatString(R.string.AiSummarySkippedChats, sources.size()));
            }
            if (failedSources > 0) {
                addNote(LocaleController.getString(R.string.AiSummaryPartial));
            }
        }

        private static String formatTime(int date) {
            return LocaleController.formatSmallDateChat(date) + ", " + LocaleController.getInstance().getFormatterDay().format(date * 1000L);
        }

        private static String formatPeriod(Portion portion) {
            String from = LocaleController.formatSmallDateChat(portion.from);
            String to = LocaleController.formatSmallDateChat(portion.to);
            if (!from.equals(to)) {
                return from + " – " + to;
            }
            var time = LocaleController.getInstance().getFormatterDay();
            return from + ", " + time.format(portion.from * 1000L) + "–" + time.format(portion.to * 1000L);
        }

        private void addNote(String text) {
            note = note.isEmpty() ? text : note + "\n" + text;
        }

        private void requestSummary() {
            cancel();
            partError = null;
            planLimit = false;
            blockedError = null;
            refused.clear();
            requestPart(0);
        }

        private void requestPart(int index) {
            var parts = portion.parts;
            // answers from the last minutes
            while (index < parts.size() && (parts.get(index).answer != null || fromCache(parts.get(index)) || refused.contains(parts.get(index).target.key))) {
                index++;
            }
            if (index >= parts.size()) {
                showSummary();
                return;
            }
            var part = parts.get(index);
            String status = LocaleController.formatString(R.string.AiSummarySummarizing, portion.count);
            if (parts.size() > 1) {
                status += "\n" + LocaleController.formatString(R.string.AiSummaryPart, index + 1, parts.size());
            }
            if (part.target.isDevice) {
                status += "\n" + LocaleController.formatString(R.string.AiSummaryDeviceWait, part.target.getDestination());
            }
            showProgress(status);
            int currentGeneration = generation;
            int current = index;
            aiTask = AiClient.complete(part.target, part.system, part.user, (answer, error) -> {
                if (currentGeneration != generation) {
                    return;
                }
                aiTask = null;
                planLimit |= error instanceof ChatGptClient.LimitException;
                if (error instanceof AiCoreClient.RefusedException || error instanceof ChatGptClient.LimitException) {
                    refused.add(part.target.key);
                }
                if (error instanceof AiProtocol.TooLongException tooLong && !part.target.isDevice
                        && shortened.merge(part.target.key, 1, Integer::sum) <= MAX_SHORTENED) {
                    part.target.learn(tooLong, SummaryPrompt.estimateTokens(part.system) + SummaryPrompt.estimateTokens(part.user));
                    limited = part.target;
                    rebuild(part.target.key);
                    // from the beginning: the finished ones keep their answers
                    requestPart(0);
                    return;
                }
                if (error instanceof AiCoreClient.BlockedException && replaceBlocked(current)) {
                    requestPart(current);
                    return;
                }
                if (error != null || answer == null) {
                    // the other models can still answer
                    String message = error == null ? null : error.getLocalizedMessage();
                    message = TextUtils.isEmpty(message) ? LocaleController.getString(R.string.ErrorOccurred) : message;
                    if (error instanceof AiCoreClient.BlockedException) {
                        blockedError = message;
                    } else {
                        partError = message;
                    }
                } else {
                    part.answer = SummaryPrompt.nameUser(answer.getText(), selfName);
                    part.cut = answer.getCut();
                    if (!part.cut) {
                        // a cut answer is not cached: asking again can give the whole one
                        cache.put(getCacheKey(part), new CachedAnswer(part.answer, SystemClock.elapsedRealtime()));
                    }
                }
                requestPart(current + 1);
            });
        }

        /**
         * The content filter of AICore stops a whole question because of a few messages, and news about a war at all.
         * The downloaded model has no such filter and gets the question instead, also on the phone. Without it the
         * question is asked in halves, so that only the messages around the stopped ones are lost.
         */
        private boolean replaceBlocked(int index) {
            var part = portion.parts.get(index);
            var other = AiClient.getUnfilteredDeviceTarget();
            if (other != null) {
                portion.parts.remove(index);
                portion.parts.addAll(index, part.to(other));
                return true;
            }
            var halves = halved < MAX_HALVED ? part.halve() : new ArrayList<Part>();
            if (halves.isEmpty()) {
                part.blockedBy = part.target;
                return false;
            }
            halved++;
            portion.parts.remove(index);
            portion.parts.addAll(index, halves);
            return true;
        }

        private void addBlockedNotes() {
            var lost = new HashSet<SummaryPrompt.Entry>();
            var replaced = new HashSet<SummaryPrompt.Entry>();
            AiClient.Target by = null;
            AiClient.Target other = null;
            for (var part : portion.parts) {
                if (part.blockedBy == null) {
                    continue;
                }
                if (part.blockedBy == part.target && part.answer == null) {
                    by = part.blockedBy;
                    lost.addAll(part.prompt.included);
                } else if (part.blockedBy != part.target && part.answer != null) {
                    by = part.blockedBy;
                    other = part.target;
                    replaced.addAll(part.prompt.included);
                }
            }
            if (!replaced.isEmpty()) {
                addNote(LocaleController.formatString(R.string.AiSummaryBlockedOther, by.getDestination(), replaced.size(), other.getDestination()));
            }
            if (!lost.isEmpty()) {
                addNote(LocaleController.formatString(R.string.AiSummaryBlocked, by.getDestination(), lost.size()));
            }
        }

        /** The questions to a model again, with the limit that it has told. */
        private void rebuild(String key) {
            int position = 0;
            while (!portion.parts.get(position).target.key.equals(key)) {
                position++;
            }
            for (int i = portion.parts.size() - 1; i >= position; i--) {
                if (portion.parts.get(i).target.key.equals(key)) {
                    portion.parts.remove(i);
                }
            }
            portion.parts.addAll(position, buildParts(portion.groups.get(key)));
            updateInfo();
        }

        private String getCacheKey(Part part) {
            return account + "|" + part.target.key + "|" + Utilities.SHA256(part.system + "\n" + part.user);
        }

        private boolean fromCache(Part part) {
            var cached = cache.get(getCacheKey(part));
            if (cached == null || cached.time < notBefore || SystemClock.elapsedRealtime() - cached.time >= RESULT_CACHE_MS) {
                return false;
            }
            part.answer = cached.text;
            return true;
        }

        private void showSummary() {
            boolean answered = false;
            boolean cut = false;
            for (var part : portion.parts) {
                answered |= part.answer != null;
                cut |= part.cut;
            }
            if (!answered) {
                fail(partError != null ? partError : blockedError, this::requestSummary);
                return;
            }
            if (cut) {
                addNote(LocaleController.getString(R.string.AiSummaryCut));
            }
            addBlockedNotes();
            if (partError != null) {
                addNote(LocaleController.formatString(kind == KIND_CHAT ? R.string.AiSummaryPartFailedChat : R.string.AiSummaryPartFailed, partError));
            }
            finishPortion();
            shown.add(portion);
            for (var part : portion.parts) {
                // only the messages that the answer leads to are needed from now on
                part.release();
                for (var entry : part.prompt.included) {
                    entry.body = null;
                }
            }
            finishedAt = SystemClock.elapsedRealtime();
            madeAt = ConnectionsManager.getInstance(account).getCurrentTime();
            kept.put(getKey(account, key), this);
            present(null, null, shown.size() - 1);
        }

        /** The next portion starts below this one. */
        private void finishPortion() {
            sheet.setSubtitle(subtitle);
            for (var source : sources) {
                if (source.done) {
                    continue;
                }
                source.counted += source.count;
                source.done = !source.older;
                source.offsetId = source.boundary;
                source.entries.clear();
                source.ids.clear();
            }
        }

        /** The text of the button for the older messages, null if there are none. */
        private String getMoreText() {
            int left = 0;
            boolean any = false;
            boolean known = true;
            for (var source : sources) {
                if (!source.done) {
                    any = true;
                    known &= source.total > source.counted;
                    left += source.total - source.counted;
                }
            }
            if (!any) {
                return null;
            }
            if (!known) {
                return LocaleController.getString(R.string.AiSummaryMore);
            }
            // the next portion holds about as many as the last one
            int next = shown.get(shown.size() - 1).count;
            next = next >= 100 ? next / 10 * 10 : next;
            if (kind == KIND_CHAT && next > 0 && left > next * 1.2f) {
                return LocaleController.formatString(R.string.AiSummaryMoreOf, next, left);
            }
            return LocaleController.formatString(R.string.AiSummaryMoreAll, left);
        }

        /**
         * Everything summarized so far.
         *
         * @param error    why the next portion has failed, or null
         * @param retry    what the button does after an error
         * @param scrollTo the portion to show, -1 to stay
         */
        private void present(String error, Runnable retry, int scrollTo) {
            if (error == null) {
                shownNote = note;
                shownSubtitle = subtitle;
            }
            var text = new SpannableStringBuilder();
            int offset = 0;
            for (int i = 0; i < shown.size(); i++) {
                if (i > 0) {
                    text.append("\n\n");
                }
                if (i == scrollTo) {
                    offset = text.length();
                }
                if (shown.size() > 1) {
                    appendHeading(text, formatPeriod(shown.get(i)), true);
                    text.append("\n");
                }
                appendPortion(text, shown.get(i));
            }
            var notes = new SpannableStringBuilder(error == null ? note : LocaleController.formatString(R.string.AiSummaryMoreFailed, error));
            appendPlanUsage(notes);
            if (error == null && limited != null && limited.getCanSaveLimit()) {
                appendLimitHint(notes, limited);
            }
            if (error == null && finishedAt > 0) {
                notes.append(notes.length() == 0 ? "" : "\n").append(LocaleController.formatString(R.string.AiSummaryMade, formatTime(madeAt)));
            }
            int newest = getNewestIfOutdated();
            sheet.setOnContinue(kind == KIND_DIGEST || !(fragment instanceof ChatActivity) ? null : this::continueReading);
            sheet.setOnNewer(newest == 0 ? null : () -> restart(newest));
            String more = error != null ? LocaleController.getString(R.string.Retry) : getMoreText();
            sheet.showResult(text, notes, more, error != null ? retry : this::loadPortion, scrollTo > 0 ? offset : scrollTo);
        }

        private void appendPortion(SpannableStringBuilder text, Portion portion) {
            String main = LocaleController.getString(R.string.AiSummaryMain);
            String other = LocaleController.getString(R.string.AiSummaryOther);
            var rest = new SpannableStringBuilder();
            boolean hasTop = false;
            for (var part : portion.parts) {
                if (part.answer == null) {
                    continue;
                }
                var entries = new HashMap<Integer, SummaryPrompt.Entry>();
                for (var entry : part.prompt.included) {
                    entries.put(entry.number, entry);
                }
                entries.remove(0);
                var popular = getPopular(part.prompt);
                var answer = MessageMarks.parse(part.answer, entries.keySet(), popular, main, other);
                for (var line : answer.top) {
                    if (!hasTop) {
                        hasTop = true;
                        appendHeading(text, main, false);
                    }
                    text.append("\n");
                    appendLine(text, line, entries, popular);
                }
                for (var line : answer.rest) {
                    // the parts of one chat go on in time, the others are about other chats
                    rest.append(rest.length() == 0 ? "" : kind != KIND_CHAT && line == answer.rest.get(0) ? "\n\n" : "\n");
                    appendLine(rest, line, entries, Collections.emptySet());
                }
            }
            if (rest.length() > 0) {
                if (hasTop) {
                    text.append("\n\n");
                    appendHeading(text, other, false);
                    text.append("\n");
                }
                text.append(rest);
            }
        }

        /** A point with the figures of the popular message and with links to its messages; a tap on it opens the main one. */
        private void appendLine(SpannableStringBuilder text, MessageMarks.Line line, Map<Integer, SummaryPrompt.Entry> entries, Set<Integer> popular) {
            int start = text.length();
            text.append(line.text);
            if (line.sources.isEmpty()) {
                return;
            }
            // the figures of one message would be wrong for a line about two popular ones
            SummaryPrompt.Entry only = null;
            int count = 0;
            for (int source : line.sources) {
                if (popular.contains(source)) {
                    only = entries.get(source);
                    count++;
                }
            }
            String figures = count == 1 ? formatFigures(only) : "";
            if (!figures.isEmpty()) {
                text.append(" · ").append(figures);
            }
            var seen = new HashSet<String>();
            // a day is shown where it changes, today at first
            String lastDay = LocaleController.formatSmallDateChat(ConnectionsManager.getInstance(account).getCurrentTime());
            for (int source : line.sources) {
                var entry = entries.get(source);
                String time = LocaleController.getInstance().getFormatterDay().format(entry.date * 1000L);
                String day = LocaleController.formatSmallDateChat(entry.date);
                if (!seen.add(entry.dialogId + day + time)) {
                    continue;
                }
                // it does not break across lines
                time = (day.equals(lastDay) ? time : day + " " + time).replace(' ', '\u00A0');
                lastDay = day;
                text.append(seen.size() == 1 ? "  " : ", ");
                int from = text.length();
                text.append(time);
                text.setSpan(new SummaryBottomSheet.ActionSpan(true, () -> openMessage(entry)), from, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            var first = entries.get(line.main);
            text.setSpan(new SummaryBottomSheet.ActionSpan(false, () -> openMessage(first)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private void appendHeading(SpannableStringBuilder text, String heading, boolean period) {
            int start = text.length();
            text.append(heading);
            var span = period ? new TypefaceSpan(AndroidUtilities.bold(), 0, Theme.key_dialogTextGray2, fragment.getResourceProvider()) : new TypefaceSpan(AndroidUtilities.bold());
            text.setSpan(span, start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private static String formatFigures(SummaryPrompt.Entry entry) {
            var figures = new ArrayList<String>();
            if (entry.reactions > 0) {
                figures.add("❤\u00A0" + LocaleController.formatShortNumber(entry.reactions, null));
            }
            if (entry.forwards > 0) {
                figures.add("↗\u00A0" + LocaleController.formatShortNumber(entry.forwards, null));
            }
            if (entry.replies > 0) {
                figures.add("💬\u00A0" + LocaleController.formatShortNumber(entry.replies, null));
            }
            if (entry.views > 0) {
                figures.add("👁\u00A0" + LocaleController.formatShortNumber(entry.views, null));
            }
            // a figure stays on one line with its sign
            return TextUtils.join("\u00A0· ", figures);
        }

        /** The last message of the summary, with the ones that came after it below. */
        private void continueReading() {
            int newestId = 0;
            for (var source : sources) {
                newestId = Math.max(newestId, source.newestId);
            }
            if (fragment instanceof ChatActivity chat) {
                dismiss();
                if (newestId > 0) {
                    chat.scrollToMessageId(newestId, 0, true, 0, true, 0);
                }
            }
        }

        /** Closes the window, the summary is kept: the button of the chat brings it back, a list of chats shows it again on return. */
        private void openMessage(SummaryPrompt.Entry entry) {
            var from = fragment;
            if (!isShown(from)) {
                return;
            }
            leaves = kind == KIND_DIGEST || !(from instanceof ChatActivity);
            dismiss();
            if (kind != KIND_DIGEST && from instanceof ChatActivity chat) {
                chat.scrollToMessageId(entry.id, 0, true, 0, true, 0);
                return;
            }
            var topic = entry.topicId == 0 ? null : from.getMessagesController().getTopicsController().findTopic(-entry.dialogId, entry.topicId);
            if (topic != null) {
                ForumUtilities.openTopic(from, -entry.dialogId, topic, entry.id);
            } else {
                var args = new Bundle();
                args.putLong(entry.dialogId > 0 ? "user_id" : "chat_id", Math.abs(entry.dialogId));
                args.putInt("message_id", entry.id);
                if (from.getMessagesController().checkCanOpenChat(args, from)) {
                    from.presentFragment(new ChatActivity(args));
                }
            }
        }

        /** A line under the summary and not a question in front of it: the summary is there without an answer. */
        private void appendLimitHint(SpannableStringBuilder notes, AiClient.Target target) {
            notes.append(notes.length() == 0 ? "" : "\n").append(LocaleController.formatString(R.string.AiSummaryTooLong, target.getTitle())).append("\n");
            appendAction(notes, R.string.AiSummaryTooLongSave, () -> {
                target.saveLimit();
                limited = null;
                note = LocaleController.getString(R.string.AiSummaryTooLongSaved);
                present(null, null, -1);
            });
            notes.append(" · ");
            appendAction(notes, R.string.AiSummaryTooLongLater, () -> {
                limited = null;
                present(null, null, -1);
            });
            notes.append(" · ");
            appendAction(notes, R.string.AiSummaryTooLongNever, () -> {
                NekoConfig.hideAiLimitHint(target.key);
                limited = null;
                present(null, null, -1);
            });
        }

        /** After the text about the used up limit. */
        private void appendPlanUsage(SpannableStringBuilder text) {
            if (planLimit) {
                text.append("\n");
                appendAction(text, R.string.ChatGptUsage, () -> Browser.openUrlInSystemBrowser(fragment.getParentActivity(), ChatGptProtocol.USAGE_URL));
            }
        }

        private static void appendAction(SpannableStringBuilder text, int name, Runnable action) {
            int start = text.length();
            text.append(LocaleController.getString(name));
            text.setSpan(new SummaryBottomSheet.ActionSpan(true, action), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private void fail(String message, Runnable retry) {
            if (TextUtils.isEmpty(message)) {
                message = LocaleController.getString(R.string.ErrorOccurred);
            }
            if (shown.isEmpty()) {
                var text = new SpannableStringBuilder(message);
                appendPlanUsage(text);
                sheet.showError(text, retry);
            } else {
                // the summary of the newer messages stays
                present(message, retry, -1);
            }
        }
    }
}

package tw.nekomimi.nekogram.summary;

import android.os.Bundle;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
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
import org.telegram.ui.ProfileActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.picker.ChatPickerActivity;
import tw.nekomimi.nekogram.settings.NekoAiModelsActivity;
import tw.nekomimi.nekogram.settings.NekoDigestSettingsActivity;

/**
 * Loads the unread messages of one chat or of a list of chats from the server
 * (nothing is marked as read) and asks the models chosen for these types of chats to summarize them.
 * A model gets only the chats of its own types: what is kept on the device never goes to a provider.
 */
public class UnreadSummaryHelper {

    private static final int PAGE_SIZE = 100;
    private static final int RECENT_FALLBACK_MESSAGES = 100;
    private static final int DIGEST_MAX_CHATS = 40;
    /** So many times the model looks for the subject of a digest before it is told that there is nothing. */
    private static final int MAX_EMPTY_PORTIONS = 3;
    private static final int DIGEST_MESSAGES_PER_CHAT = 100;
    // an accidentally closed summary is shown again instead of being paid for twice
    private static final long RESULT_CACHE_MS = 10 * 60 * 1000L;

    private static final int KIND_CHAT = 0;
    private static final int KIND_TOPICS = 1;
    private static final int KIND_DIGEST = 2;
    // questions about the whole chat, without a summary
    private static final int KIND_QUESTIONS = 3;
    // instead of the id of a chat
    static final long ALL_CHANNELS = 0;
    // a summary of some time is kept next to the usual one
    private static final String PERIOD_KEY = "|period";
    // of a link with the name of a chat
    private static final int MAX_LABEL_CHARS = 20;

    // a small model mixes up the chats when there are many of them in one prompt
    private static final int DEVICE_CHATS_PER_PROMPT = 8;
    private static final int MAX_GROUP_TITLES = 3;
    private static final int SOURCES_AT_ONCE = 4;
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

    /** Knows what there is to summarize. */
    public interface Starter {
        /**
         * Makes a new summary.
         *
         * @param on      the screen that shows it: the last one can have been opened on another one from the bar
         * @param afterId only of the messages after this one, 0 for all the unread ones
         * @param again   the user wants another one of the same messages
         * @param period  of the messages from this time, read or not; null for the usual summary
         */
        void start(BaseFragment on, int afterId, boolean again, Period period);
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
        // the same for "everything again": the first one can be given up for the latest messages
        final int startId;
        // the oldest message of all the portions
        int oldestId = Integer.MAX_VALUE;
        int limit;
        // the time that the user has chosen, 0 for the unread messages
        int from;
        // the first second after it, 0 until now
        int to;
        // number of unread messages, 0 if unknown
        final int total;
        AiClient.Target target;
        // the limit comes from the number of unread messages, not from the settings
        final boolean limitIsCount;
        boolean recentFallback;

        // the portion starts below this message, 0 for the newest one
        int offsetId;
        // unread messages in the summaries that are already shown, as Telegram counts them
        int counted;
        // nothing is left for another portion
        boolean done;
        // this portion could not be loaded
        boolean failed;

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
        // the ones that are not read as text yet
        final LinkedHashMap<SummaryPrompt.Entry, MessageObject> voices = new LinkedHashMap<>();
        // for a digest that is posted
        final ArrayList<Picture> pictures = new ArrayList<>();

        Source(AiClient.Target target, long dialogId, long topicId, String title, String type, int minId, int limit, int total, boolean limitIsCount) {
            this.target = target;
            this.dialogId = dialogId;
            this.topicId = topicId;
            this.title = title;
            this.type = type;
            this.minId = Math.max(0, minId);
            startId = this.minId;
            this.maxMessages = Math.max(1, limit);
            this.limit = maxMessages;
            this.total = Math.max(0, total);
            this.limitIsCount = limitIsCount;
        }

        /** Everything from some time, whether it is read or not. */
        Source during(int from, int to) {
            this.from = from;
            this.to = to;
            return this;
        }

        /** After this message everything is in the summary, 0 if unknown. */
        int getStart() {
            return startId > 0 && !recentFallback ? startId : oldestId == Integer.MAX_VALUE ? 0 : Math.max(0, oldestId - 1);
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
            voices.clear();
            pictures.clear();
        }
    }

    private record Picture(int messageId, long albumId, TLRPC.Photo photo) {
    }

    private static class Page {
        final ArrayList<SummaryPrompt.Entry> entries = new ArrayList<>();
        final LinkedHashMap<SummaryPrompt.Entry, MessageObject> voices = new LinkedHashMap<>();
        final ArrayList<Picture> pictures = new ArrayList<>();
        final ArrayList<Integer> ids = new ArrayList<>();
        int received;
        int lowestId = Integer.MAX_VALUE;
        int newestId;
        int chars;
        boolean noforwards;
        // there are messages from before the chosen time
        boolean ended;
    }

    /** A screen that shows a summary again when the user comes back to it. */
    public interface ReturnHost {
        /** @param onReturn runs once, the next time the screen is resumed */
        void setOnReturn(Runnable onReturn);
    }

    /** A window that comes back together with the screen that it was on. */
    interface Returning {
        boolean isOpen();

        /** @return false if the screen cannot show it yet */
        boolean reopen();
    }

    /** Secret chats have no server history and are never sent to an AI provider. */
    public static boolean canSummarize(long dialogId) {
        return dialogId != 0 && !DialogObject.isEncryptedDialog(dialogId) && !DialogObject.isFolderDialogId(dialogId);
    }

    static String getKey(int account, String key) {
        // another user can log in on the place of this one
        return UserConfig.getInstance(account).getClientUserId() + "|" + getLanguage() + "|" + key;
    }

    /** English name of the language of the summaries. */
    static String getLanguage() {
        String code = NekoConfig.aiSummaryLanguage.isEmpty() ? NekoConfig.translationTarget : NekoConfig.aiSummaryLanguage;
        if (!TextUtils.isEmpty(code) && !"app".equals(code)) {
            // with the country or the script: they tell apart the kinds of Portuguese and Chinese
            return Locale.forLanguageTag(code.replace('_', '-')).getDisplayName(Locale.ENGLISH);
        }
        var locale = LocaleController.getInstance().getCurrentLocale();
        return locale == null ? "English" : locale.getDisplayLanguage(Locale.ENGLISH);
    }

    /** Its code, without the country. */
    static String getLanguageCode() {
        String code = NekoConfig.aiSummaryLanguage.isEmpty() ? NekoConfig.translationTarget : NekoConfig.aiSummaryLanguage;
        var locale = TextUtils.isEmpty(code) || "app".equals(code) ? LocaleController.getInstance().getCurrentLocale() : Locale.forLanguageTag(code.replace('_', '-'));
        return locale == null || locale.getLanguage().isEmpty() ? "en" : locale.getLanguage();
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

    private static String getQuestionsKey(long dialogId, long topicId) {
        return "ask|" + dialogId + "|" + topicId;
    }

    /** There is a summary that {@link #openChat} shows without asking a model, or answers that have led to a message of the chat. */
    public static boolean hasSummary(int account, long dialogId, long topicId) {
        return getLeft(account, dialogId, topicId) != null || getKept(account, getChatKey(dialogId, topicId)) != null;
    }

    /** The answers, or the summary of some time, that have led to the message on the screen; null if there are none. */
    private static Job getLeft(int account, long dialogId, long topicId) {
        for (var key : new String[]{getQuestionsKey(dialogId, topicId), getChatKey(dialogId, topicId) + PERIOD_KEY}) {
            var job = getKept(account, key);
            if (job != null && job.left) {
                return job;
            }
        }
        return null;
    }

    /** How many unread messages came after the summary of the chat, 0 if there is no summary. */
    public static int getNewerCount(int account, long dialogId, long topicId) {
        var job = getKept(account, getChatKey(dialogId, topicId));
        return job == null ? 0 : job.getNewerCount();
    }

    /**
     * Shows the last summary of the chat as it was left, or makes the first one.
     *
     * @param back the user goes back to the answers if one of them has led to the message on the screen
     */
    public static void openChat(BaseFragment fragment, long dialogId, long topicId, Starter starter, boolean back) {
        var left = back ? getLeft(fragment.getCurrentAccount(), dialogId, topicId) : null;
        if (left != null && isShown(fragment)) {
            left.reopen(fragment, left.kind == KIND_QUESTIONS ? null : starter);
        } else {
            open(fragment, getChatKey(dialogId, topicId), starter);
        }
    }

    /** The user chooses the time for a summary of the chat. */
    public static void openChatPeriod(BaseFragment fragment, long dialogId, long topicId, Starter starter) {
        if (isShown(fragment)) {
            pickPeriod(fragment, getChatKey(dialogId, topicId), null, null, null, starter);
        }
    }

    /**
     * The same for a folder.
     *
     * @param folderId of the archive, or 0
     * @param filter   the folder of the user, null for all the chats
     * @param choose   the user chooses the time, otherwise it is about the unread messages
     */
    public static void openFolder(BaseFragment fragment, int folderId, MessagesController.DialogFilter filter, boolean choose) {
        int account = fragment.getCurrentAccount();
        // it is read again for each summary: the window can be in the bar for a day, and must not hold the screen
        openDialogs(fragment, filter == null ? "folder" + folderId : "filter" + filter.id, () -> {
            var controller = MessagesController.getInstance(account);
            var dialogs = new ArrayList<>(filter == null ? controller.getDialogs(folderId) : controller.getAllDialogs());
            if (filter != null) {
                // it can have been changed since then, on another device too
                var folder = controller.dialogFiltersById.get(filter.id, filter);
                dialogs.removeIf(dialog -> !folder.includesDialog(AccountInstance.getInstance(account), dialog.id));
            }
            return dialogs;
        }, filter == null || TextUtils.isEmpty(filter.name) ? LocaleController.getString(R.string.FilterAllChats) : filter.name, choose);
    }

    /** @param list tells apart the lists */
    private static void openDialogs(BaseFragment fragment, String list, Supplier<List<TLRPC.Dialog>> dialogs, CharSequence title, boolean choose) {
        if (!isShown(fragment)) {
            return;
        }
        var starter = new Starter() {
            @Override
            public void start(BaseFragment on, int afterId, boolean again, Period period) {
                summarizeDialogs(on, list, null, dialogs.get(), title, period, period != null, this, again, false, 0);
            }
        };
        if (choose) {
            pickPeriod(fragment, getListKey(list), null, null, null, starter);
        } else {
            openDialogs(fragment, list, starter);
        }
    }

    /**
     * Of a chat that is not on the screen: only what is unread there now is known, not where the unread messages began
     * before it was opened.
     */
    private static Starter ofChat(long dialogId, long topicId, CharSequence title) {
        return new Starter() {
            @Override
            public void start(BaseFragment on, int afterId, boolean again, Period period) {
                if (period != null) {
                    summarizeChat(on, dialogId, topicId, title, period, this, again);
                    return;
                }
                var controller = on.getMessagesController();
                int readId = 0;
                int newestId = 0;
                int unread = 0;
                if (topicId != 0) {
                    var topic = controller.getTopicsController().findTopic(-dialogId, topicId);
                    if (topic != null) {
                        readId = topic.read_inbox_max_id;
                        newestId = topic.top_message;
                        unread = topic.unread_count;
                    }
                } else {
                    var dialog = controller.dialogs_dict.get(dialogId);
                    if (dialog != null) {
                        readId = getReadInboxMaxId(controller, dialog);
                        newestId = dialog.top_message;
                        unread = dialog.unread_count;
                    }
                }
                if (afterId > 0) {
                    // what the user has read since the summary is left out, unless there is nothing else
                    summarizeChat(on, dialogId, topicId, title, unread > 0 ? Math.max(afterId, readId) : afterId, 0, this, again);
                    return;
                }
                var topics = topicId == 0 ? getUnreadTopics(controller, dialogId) : null;
                if (topics == null) {
                    summarizeChat(on, dialogId, topicId, title, unread > 0 ? readId : Math.max(readId, newestId), unread, this, again);
                } else if (!summarizeTopics(on, dialogId, title, topics, this, again)) {
                    // the read position of a forum does not follow its topics
                    summarizeChat(on, dialogId, 0, title, 0, 0, this, again);
                }
            }
        };
    }

    /**
     * @param usual   what the usual summary is about, null if no summary is open
     * @param current what the open one is about, null for the usual one
     * @param before  closes the open one, or null
     */
    private static PeriodPicker pickPeriod(BaseFragment fragment, String key, String usual, Period current, Runnable before, Starter starter) {
        Consumer<Runnable> replace = action -> {
            if (before != null) {
                before.run();
            }
            if (isShown(fragment)) {
                action.run();
            }
        };
        var picker = new PeriodPicker(fragment.getParentActivity(), fragment.getResourceProvider(), period -> replace.accept(() -> {
            var folded = AiTabs.find(getKey(fragment.getCurrentAccount(), key + PERIOD_KEY));
            if (period == null) {
                open(fragment, key, starter);
            } else if (folded != null && folded.isWorking() && folded.owner instanceof Job job && period.equals(job.period)) {
                // it is being made in the bar
                folded.open(fragment);
            } else {
                starter.start(fragment, 0, false, period);
            }
        })).setUsual(usual).setCurrent(current);
        var last = getKept(fragment.getCurrentAccount(), key + PERIOD_KEY);
        if (last != null && !last.isOpen() && !last.shown.isEmpty()) {
            picker.setKept(last.period, last.madeAt, () -> replace.accept(() -> last.reopen(fragment, starter)));
        }
        picker.show();
        return picker;
    }

    /** The next visit does not begin with the answers of this one. */
    public static void onChatClosed(int account, long dialogId, long topicId) {
        for (var left = getLeft(account, dialogId, topicId); left != null; left = getLeft(account, dialogId, topicId)) {
            left.left = false;
        }
    }

    /** Questions about everything that has been written in the chat. */
    public static void askChat(BaseFragment fragment, long dialogId, long topicId, CharSequence title) {
        if (!isShown(fragment) || !canSummarize(dialogId)) {
            return;
        }
        if (openLast(fragment, getQuestionsKey(dialogId, topicId), null) != null) {
            return;
        }
        var controller = fragment.getMessagesController();
        var target = getTarget(controller, dialogId);
        if (!checkReady(fragment, target)) {
            return;
        }
        var sources = new ArrayList<Source>();
        sources.add(new Source(target, dialogId, topicId, title == null ? "" : title.toString(), topicId != 0 ? "forum topic" : getDialogType(controller, dialogId), 0, 1, 0, false));
        // there is no summary to go on with
        sources.get(0).done = true;
        new Job(fragment, getQuestionsKey(dialogId, topicId), sources, title, KIND_QUESTIONS, false).openQuestions();
    }

    /** What {@link #askChannels} is called. */
    static int getFindTitle() {
        return NekoConfig.aiSearchGroups ? R.string.AiFindGroups : R.string.AiFindPosts;
    }

    /** Finds posts in all the channels by a description, and what is told about it in the groups. */
    public static void askChannels(BaseFragment fragment) {
        if (!isShown(fragment)) {
            return;
        }
        if (openLast(fragment, getQuestionsKey(ALL_CHANNELS, 0), null) != null) {
            return;
        }
        var target = getTarget(fragment.getMessagesController(), ALL_CHANNELS);
        if (!checkReady(fragment, target)) {
            return;
        }
        var title = LocaleController.getString(NekoConfig.aiSearchGroups ? R.string.AiFindGroupsSubtitle : R.string.AiFindPostsSubtitle);
        new Job(fragment, getQuestionsKey(ALL_CHANNELS, 0), getChannels(target, title), title, KIND_QUESTIONS, false).openQuestions();
    }

    /**
     * @param list tells apart the lists of chats
     * @return false if the screen cannot show it yet
     */
    static boolean openDialogs(BaseFragment fragment, String list, Starter starter) {
        return open(fragment, getListKey(list), starter);
    }

    private static String getListKey(String list) {
        return "list|" + list;
    }

    /** @return false if the screen cannot show it yet */
    private static boolean open(BaseFragment fragment, String key, Starter starter) {
        if (!isShown(fragment)) {
            return false;
        }
        var opened = openLast(fragment, key, starter);
        if (opened == null) {
            starter.start(fragment, 0, false, null);
            return true;
        }
        return opened;
    }

    /**
     * What there is already: the folded window, or what is kept without one.
     *
     * @return null if there is nothing, false if the screen cannot show it yet
     */
    private static Boolean openLast(BaseFragment fragment, String key, Starter starter) {
        var last = getKept(fragment.getCurrentAccount(), key);
        var folded = AiTabs.find(getKey(fragment.getCurrentAccount(), key));
        if (folded != null && folded.owner != last) {
            // one that has failed is tried again from the start, unless there is an older one: then it tells why that is not renewed
            if (folded.isWorking() || folded.hasFailed() == (last != null)) {
                return folded.open(fragment);
            }
            if (last != null) {
                // a digest has been made in the background since then
                folded.close();
            }
        }
        return last == null ? null : last.reopen(fragment, starter);
    }

    /**
     * The window was closed after a tap on a link or on a message of another chat. If that opens another screen, the
     * window is shown again when the user is back.
     */
    static void watchLeaving(BaseFragment fragment, Returning window) {
        if (fragment instanceof ReturnHost) {
            watchLeaving(fragment, window, LEAVE_TRIES);
        }
    }

    private static void watchLeaving(BaseFragment fragment, Returning window, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!isShown(fragment) || window.isOpen() || !LaunchActivity.isResumed) {
                return;
            }
            // the window can still be closing
            if (fragment.isPaused() && fragment.getVisibleDialog() == null) {
                ((ReturnHost) fragment).setOnReturn(() -> returnTo(fragment, window, RETURN_TRIES));
            } else if (tries > 1) {
                watchLeaving(fragment, window, tries - 1);
            }
        }, LEAVE_DELAY_MS);
    }

    /** The user is back from a screen that the window has opened. */
    private static void returnTo(BaseFragment fragment, Returning window, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!isShown(fragment) || fragment.isPaused() || fragment.getVisibleDialog() != null || window.isOpen()) {
                return;
            }
            // not shown before the end of the transition
            if (!window.reopen() && tries > 1) {
                returnTo(fragment, window, tries - 1);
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

    /** How many unread messages came after this one, 0 if it is not known. */
    static int getUnreadAfter(MessagesController controller, long dialogId, long topicId, int id) {
        if (topicId != 0) {
            var topic = controller.getTopicsController().findTopic(-dialogId, topicId);
            return topic == null || topic.read_inbox_max_id < id ? 0 : topic.unread_count;
        }
        var dialog = controller.dialogs_dict.get(dialogId);
        return dialog == null || getReadInboxMaxId(controller, dialog) < id ? 0 : dialog.unread_count;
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
        int limit = SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume] * GroupReader.getMax(target);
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
        if (again) {
            addSummarized(fragment, getChatKey(dialogId, topicId), sources);
        }
        new Job(fragment, getChatKey(dialogId, topicId), sources, title, KIND_CHAT, false).start(starter, again);
    }

    /** The messages of the chat from some time, whether they are read or not. */
    public static void summarizeChat(BaseFragment fragment, long dialogId, long topicId, CharSequence title, Period period, Starter starter, boolean again) {
        if (!isShown(fragment) || !canSummarize(dialogId)) {
            return;
        }
        var controller = fragment.getMessagesController();
        var target = getTarget(controller, dialogId);
        if (!checkReady(fragment, target)) {
            return;
        }
        String name = title == null ? "" : title.toString();
        int from = period.getStart(fragment.getConnectionsManager().getCurrentTime());
        var sources = new ArrayList<Source>();
        boolean skipped = false;
        var topics = topicId == 0 ? getTopicsSince(controller, dialogId, from) : null;
        if (topics != null) {
            for (var topic : topics) {
                if (sources.size() >= DIGEST_MAX_CHATS) {
                    skipped = true;
                    break;
                }
                sources.add(new Source(target, dialogId, topic.id, name + " / " + topic.title, "forum topic", 0, DIGEST_MESSAGES_PER_CHAT, 0, false).during(from, period.to()));
            }
        }
        int kind = sources.isEmpty() ? KIND_CHAT : KIND_TOPICS;
        if (sources.isEmpty()) {
            sources.add(new Source(target, dialogId, topicId, name, topicId != 0 ? "forum topic" : getDialogType(controller, dialogId), 0, SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume] * GroupReader.getMax(target), 0, false).during(from, period.to()));
        }
        var job = new Job(fragment, getChatKey(dialogId, topicId) + PERIOD_KEY, sources, title, kind, skipped);
        job.setPeriod(period, true);
        job.start(starter, again);
    }

    /** The topics of a forum that have messages from this time on; null if this is not a forum or its topics are not loaded. */
    private static ArrayList<TLRPC.TL_forumTopic> getTopicsSince(MessagesController controller, long dialogId, int from) {
        var chat = dialogId < 0 ? controller.getChat(-dialogId) : null;
        var topics = chat == null || !chat.forum ? null : controller.getTopicsController().getTopics(chat.id);
        if (topics == null) {
            return null;
        }
        var result = new ArrayList<TLRPC.TL_forumTopic>();
        for (var topic : topics) {
            if (topic != null && topic.topMessage != null && topic.topMessage.date >= from) {
                result.add(topic);
            }
        }
        return result;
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
        if (topics.isEmpty() && !(again && getKept(fragment.getCurrentAccount(), getChatKey(dialogId, 0)) != null)) {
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
        if (again) {
            skipped |= addSummarized(fragment, getChatKey(dialogId, 0), sources);
        }
        new Job(fragment, getChatKey(dialogId, 0), sources, title, KIND_TOPICS, skipped).start(starter, again);
        return true;
    }

    /**
     * "Everything again" is also about the messages that are in the last summary: they are read by now.
     *
     * @return some chats of the last summary are left out, there are too many
     */
    private static boolean addSummarized(BaseFragment fragment, String key, ArrayList<Source> sources) {
        var last = getKept(fragment.getCurrentAccount(), key);
        if (last == null) {
            return false;
        }
        boolean skipped = false;
        for (var old : last.sources) {
            int start = old.getStart();
            if (start == 0 || !canSummarize(old.dialogId)) {
                continue;
            }
            int index = 0;
            while (index < sources.size() && (sources.get(index).dialogId != old.dialogId || sources.get(index).topicId != old.topicId)) {
                index++;
            }
            if (index == sources.size() && index >= DIGEST_MAX_CHATS) {
                skipped = true;
                continue;
            }
            var now = index < sources.size() ? sources.get(index) : null;
            if (now != null && now.minId > 0 && !now.recentFallback) {
                start = Math.min(start, now.minId);
            }
            var source = new Source(getTarget(fragment.getMessagesController(), old.dialogId), old.dialogId, old.topicId, old.title, old.type, start, old.maxMessages, 0, false);
            if (now == null) {
                sources.add(source);
            } else {
                sources.set(index, source);
            }
        }
        return skipped;
    }

    /** Asks which of the chats to summarize, the last choice is marked. */
    public static void chooseDialogs(BaseFragment fragment) {
        if (!isShown(fragment)) {
            return;
        }
        long user = fragment.getUserConfig().getClientUserId();
        fragment.presentFragment(new ChatPickerActivity(LocaleController.getString(R.string.AiSummaryChosenTitle), NekoConfig.getAiSummaryChats(user), chats -> {
            NekoConfig.setAiSummaryChats(user, chats);
            openChosen(fragment, chats);
        }).setOnlyUnread().setRequired());
    }

    /** The user has named these chats, so the muted ones are not left out. What to take from them is asked first. */
    private static void openChosen(BaseFragment fragment, Set<Long> chats) {
        if (!isShown(fragment)) {
            return;
        }
        var controller = fragment.getMessagesController();
        String name = chats.size() == 1 ? getDialogTitle(controller, chats.iterator().next()) : "";
        String title = TextUtils.isEmpty(name) ? LocaleController.formatPluralString("Chats", chats.size()) : name;
        // the same chats have the same summary
        String list = "chosen" + TextUtils.join(",", new TreeSet<>(chats));
        pickPeriod(fragment, getListKey(list), LocaleController.getString(R.string.AiPeriodUnread), null, null, withMuted(list, title, chats.size(), () -> {
            var dialogs = new ArrayList<TLRPC.Dialog>();
            for (long id : chats) {
                var dialog = controller.dialogs_dict.get(id);
                if (dialog != null) {
                    dialogs.add(dialog);
                }
            }
            return dialogs;
        }));
    }

    /** @param count how many chats there must be, some of them can be not loaded yet */
    private static Starter withMuted(String list, CharSequence title, int count, Supplier<List<TLRPC.Dialog>> dialogs) {
        return new Starter() {
            @Override
            public void start(BaseFragment on, int afterId, boolean again, Period period) {
                var loaded = dialogs.get();
                summarizeDialogs(on, list, null, loaded, title, period, period != null, this, again, true, count - loaded.size());
            }
        };
    }

    /** Something new is only in the chats that are left out. */
    private static void offerMuted(BaseFragment fragment, String list, List<TLRPC.Dialog> dialogs, CharSequence title, Period period) {
        // not in place of the usual summary, that one is asked for again
        String all = list + "|muted";
        var starter = withMuted(all, title, dialogs.size(), () -> dialogs);
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSummary))
                .setMessage(LocaleController.getString(R.string.AiSummaryMutedAsk))
                .setPositiveButton(LocaleController.getString(R.string.AiSummaryMutedToo), (dialog, which) -> {
                    if (period == null) {
                        open(fragment, getListKey(all), starter);
                    } else {
                        var last = getKept(fragment.getCurrentAccount(), getListKey(all) + PERIOD_KEY);
                        if (last != null && !last.isOpen() && !last.shown.isEmpty() && period.equals(last.period)) {
                            last.reopen(fragment, starter);
                        } else {
                            starter.start(fragment, 0, false, period);
                        }
                    }
                })
                .setNeutralButton(LocaleController.getString(R.string.AiSummaryMutedChoose), (dialog, which) -> chooseDialogs(fragment))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .forceVerticalButtons()
                .create());
    }

    /**
     * A daily digest while the user looks at it.
     *
     * @param period null for the one from its settings
     */
    static void summarizeDialogs(BaseFragment fragment, Digest digest, List<TLRPC.Dialog> dialogs, Period period, Starter starter, boolean again) {
        summarizeDialogs(fragment, DailyDigest.getList(digest), digest, dialogs, DailyDigest.getTitle(digest), period == null ? digest.getPeriod() : period, period != null, starter, again, false, 0);
    }

    /**
     * A digest of everything that the channels write about something, only once.
     *
     * @param timed the user has chosen the time, whatever the query tells
     */
    private static void summarizeFound(BaseFragment fragment, String query, Period usual, boolean timed) {
        var digest = new Digest(Digest.ONCE, fragment.getUserConfig().getClientUserId());
        digest.setQuery(query);
        digest.name = LocaleController.formatString(R.string.AiFindPostsDigestOf, digest.query);
        digest.period = usual;
        digest.timed = timed;
        open(fragment, getListKey(DailyDigest.getList(digest)), new Starter() {
            @Override
            public void start(BaseFragment on, int afterId, boolean again, Period period) {
                summarizeDialogs(on, digest, Collections.emptyList(), period, this, again);
            }
        });
    }

    /**
     * @param once      the period is not from the settings
     * @param withMuted whatever the settings say
     * @param missing   how many of the chats are not loaded, so they are not among the dialogs
     */
    private static void summarizeDialogs(BaseFragment fragment, String list, Digest digest, List<TLRPC.Dialog> dialogs, CharSequence title, Period period, boolean once, Starter starter, boolean again, boolean withMuted, int missing) {
        if (!isShown(fragment)) {
            return;
        }
        String key = getListKey(list) + (once ? PERIOD_KEY : "");
        if (digest != null && digest.isSearch()) {
            var target = getTarget(fragment.getMessagesController(), ALL_CHANNELS);
            if (checkReady(fragment, target)) {
                var job = new Job(fragment, key, getChannels(target, title), title, KIND_DIGEST, false);
                job.setDigest(digest);
                job.setPeriod(period, once);
                job.start(starter, again);
            }
            return;
        }
        var collector = new Collector(fragment.getCurrentAccount(), false, digest, period, false);
        collector.withMuted = withMuted;
        collector.addAll(dialogs);
        if (again && period == null) {
            collector.skipped |= addSummarized(fragment, key, collector.sources);
        }
        if (collector.sources.isEmpty()) {
            if (collector.muted > 0 && digest == null) {
                offerMuted(fragment, list, dialogs, title, period);
                return;
            }
            int message = missing > 0 ? R.string.AiSummaryPartial : collector.muted > 0 ? R.string.AiSummaryOnlyMuted : period != null ? R.string.AiPeriodNothing : R.string.AiSummaryNoUnread;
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
        var job = new Job(fragment, key, collector.sources, title, KIND_DIGEST, collector.skipped);
        job.missingChats = missing;
        job.setDigest(digest);
        job.setPeriod(period, once);
        if (destinations.isEmpty()) {
            job.start(starter, again);
            return;
        }
        var message = new StringBuilder();
        if (period != null) {
            message.append(job.getFullTitle()).append("\n\n");
        }
        for (var destination : destinations.entrySet()) {
            message.append(LocaleController.formatString(period != null ? R.string.AiSummaryConfirmPeriod : R.string.AiSummaryConfirm, destination.getValue(), destination.getKey())).append("\n\n");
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

    interface BackgroundCallback {
        /**
         * @param text   for a notification, null together with the error if nothing is unread
         * @param hidden the notifications of one of these chats do not show the text of its messages
         * @param post   the same for the chat that gets the digest, null if there is none
         */
        void onResult(String text, String error, boolean hidden, DigestPost post);
    }

    /**
     * A daily digest: nobody sees how it is made, and the user has agreed to it in the settings.
     *
     * @param onScreen the app is open at the beginning
     * @param delay    the chosen time begins so many seconds earlier
     * @return cancels it, the callback is not called then
     */
    static Runnable summarizeInBackground(int account, Digest digest, List<TLRPC.Dialog> dialogs, boolean onScreen, int delay, BackgroundCallback callback) {
        var collector = new Collector(account, !onScreen, digest, digest.getPeriod(), digest.isPosted());
        collector.from = Math.max(0, collector.from - delay);
        if (digest.isSearch()) {
            var target = collector.getTarget(ALL_CHANNELS);
            if (target != null) {
                collector.sources.addAll(getChannels(target, DailyDigest.getTitle(digest)));
            }
        } else {
            collector.addAll(dialogs);
        }
        if (collector.sources.isEmpty()) {
            callback.onResult(null, collector.notReady, false, null);
            return () -> {
            };
        }
        var job = new Job(account, getListKey(DailyDigest.getList(digest)), collector.sources, DailyDigest.getTitle(digest), KIND_DIGEST, collector.skipped);
        job.setDigest(digest);
        job.setPeriod(digest.getPeriod(), false);
        job.delay = delay;
        job.runInBackground(collector.notReady, callback);
        return job::cancelInBackground;
    }

    /** Instead of the chats: the search tells later which channels write about it. */
    private static ArrayList<Source> getChannels(AiClient.Target target, CharSequence title) {
        var source = new Source(target, ALL_CHANNELS, 0, title.toString(), "channel", 0, 1, 0, false);
        source.done = true;
        return new ArrayList<>(Collections.singletonList(source));
    }

    private static final String DIGEST_FILE = "ai_digest";
    /** So many times after one point. */
    private static final int MAX_SHOWN_SOURCES = 3;

    private static File getDigestFile(int id) {
        return new File(ApplicationLoader.applicationContext.getNoBackupFilesDir(), DIGEST_FILE + "_" + id + ".json");
    }

    private static void saveDigest(Job job) {
        String text;
        try {
            text = job.write().toString();
        } catch (JSONException e) {
            FileLog.e(e);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            var file = new AtomicFile(getDigestFile(job.digest.id));
            FileOutputStream stream = null;
            try {
                stream = file.startWrite();
                stream.write(text.getBytes(StandardCharsets.UTF_8));
                file.finishWrite(stream);
            } catch (IOException e) {
                file.failWrite(stream);
                FileLog.e(e);
            }
        });
    }

    /** The app has been stopped since the digest was made. */
    static void loadSavedDigest(int account, Digest digest) {
        String key = getListKey(DailyDigest.getList(digest));
        var file = getDigestFile(digest.id);
        if (getKept(account, key) != null || !file.exists()) {
            return;
        }
        try {
            var json = new JSONObject(new String(new AtomicFile(file).readFully(), StandardCharsets.UTF_8));
            // another user or another language has another key
            if (getKey(account, key).equals(json.getString("key"))) {
                var job = Job.read(account, key, json);
                if (job != null) {
                    job.setDigest(digest);
                    kept.put(getKey(account, key), job);
                }
            }
        } catch (IOException | JSONException e) {
            FileLog.e(e);
        }
    }

    /** The old one is not shown any more: a new one is made, or the digest is off. */
    static void forgetDigest(Digest digest) {
        kept.values().removeIf(job -> job.digest != null && job.digest.id == digest.id);
        // one that is being made for the user goes on
        AiTabs.close(window -> !window.isWorking() && window.owner instanceof Job job && job.digest != null && job.digest.id == digest.id);
        Utilities.globalQueue.postRunnable(() -> new AtomicFile(getDigestFile(digest.id)).delete());
    }

    /** The ones that are too old, or of digests that are deleted. */
    static void cleanSavedDigests() {
        Utilities.globalQueue.postRunnable(() -> {
            var files = ApplicationLoader.applicationContext.getNoBackupFilesDir().listFiles((directory, name) -> name.startsWith(DIGEST_FILE));
            if (files == null) {
                return;
            }
            for (var file : files) {
                boolean known = false;
                for (var digest : Digest.read(NekoConfig.aiDigests)) {
                    known |= (digest.on || digest.isPosted()) && file.getName().startsWith(getDigestFile(digest.id).getName());
                }
                if (!known || Math.abs(System.currentTimeMillis() - file.lastModified()) > KEEP_MS) {
                    file.delete();
                }
            }
        });
    }

    static void forgetUser(long user) {
        ChannelLanguages.forgetUser(user);
        AiTabs.close(window -> window.user == user);
        kept.keySet().removeIf(key -> key.startsWith(user + "|"));
        cache.clear();
    }

    /** Picks the chats and forum topics with unread messages out of a list of dialogs. */
    private static class Collector {
        final MessagesController controller;
        // the app is closed: some models do not work then, and nobody can be asked to set one up
        final boolean background;
        // chats that the user has chosen one by one are in the digest even if they are muted
        private final Digest digest;
        // null for the unread messages
        private final Period period;
        // its first second
        private int from;
        // other people can see the result
        private final boolean posted;
        // why chats are left out there
        String notReady;
        final ArrayList<Source> sources = new ArrayList<>();
        final HashSet<Long> seen = new HashSet<>();
        // the user has chosen the chats one by one, or has agreed to the muted ones
        boolean withMuted;
        // chats left out because they are muted
        int muted;
        // chats left out because there are too many
        boolean skipped;

        Collector(int account, boolean background, Digest digest, Period period, boolean posted) {
            controller = MessagesController.getInstance(account);
            this.background = background;
            this.digest = digest;
            this.period = period;
            from = period == null ? 0 : period.getStart(ConnectionsManager.getInstance(account).getCurrentTime());
            this.posted = posted;
        }

        void addAll(List<TLRPC.Dialog> dialogs) {
            for (var dialog : dialogs) {
                if (dialog instanceof TLRPC.TL_dialogCommunity) {
                    // a community shown as one row: its chats are not in the list themselves
                    for (var member : controller.getDialogsByCommunity(dialog.community_id)) {
                        add(member);
                    }
                } else {
                    add(dialog);
                }
            }
        }

        private AiClient.Target getTarget(long dialogId) {
            var target = UnreadSummaryHelper.getTarget(controller, dialogId);
            if (!background) {
                return target;
            }
            var other = DailyDigest.getBackgroundTarget(target);
            if (other != null && other.isReady()) {
                return other;
            }
            notReady = other == null ? LocaleController.formatString(R.string.AiDigestNeedsApp, target.getDestination()) : other.getNotReadyText();
            return null;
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
            if (period != null) {
                addSince(dialog, title);
                return;
            }
            var topics = getUnreadTopics(controller, dialog.id);
            if (topics != null) {
                // the unread counter and the read position of a forum dialog do not follow its topics
                for (var topic : topics) {
                    var target = accept(dialog.id, topic.topicId) ? getTarget(dialog.id) : null;
                    if (target != null) {
                        add(target, dialog.id, topic.topicId, title + " / " + topic.title, "forum topic", topic.readMaxId, topic.unreadCount);
                    }
                }
                return;
            }
            if (dialog.unread_count <= 0 || posted && dialog.top_message <= digest.getReached(dialog.id, 0)) {
                return;
            }
            var target = accept(dialog.id, 0) ? getTarget(dialog.id) : null;
            if (target != null) {
                add(target, dialog.id, 0, title, getDialogType(controller, dialog.id), getReadInboxMaxId(controller, dialog), dialog.unread_count);
            }
        }

        /** With messages from the chosen time, or perhaps only from after it: this is seen later. */
        private void addSince(TLRPC.Dialog dialog, String title) {
            var topics = getTopicsSince(controller, dialog.id, from);
            if (topics != null && !topics.isEmpty()) {
                for (var topic : topics) {
                    addSince(dialog.id, topic.id, title + " / " + topic.title, "forum topic", topic.top_message);
                }
            } else if (dialog.last_message_date >= from) {
                addSince(dialog.id, 0, title, getDialogType(controller, dialog.id), dialog.top_message);
            }
        }

        private void addSince(long dialogId, long topicId, String title, String type, int newestId) {
            int reached = posted ? digest.getReached(dialogId, topicId) : 0;
            if (reached > 0 && newestId <= reached) {
                return;
            }
            var target = accept(dialogId, topicId) ? getTarget(dialogId) : null;
            if (target != null) {
                sources.add(new Source(target, dialogId, topicId, title, type, reached, DIGEST_MESSAGES_PER_CHAT, 0, false).during(from, period.to()));
            }
        }

        private void add(AiClient.Target target, long dialogId, long topicId, String title, String type, int readMaxId, int unreadCount) {
            int reached = posted ? digest.getReached(dialogId, topicId) : 0;
            // how many of the unread messages have not been in a post is not known
            sources.add(new Source(target, dialogId, topicId, title, type, Math.max(readMaxId, reached), DIGEST_MESSAGES_PER_CHAT, reached > readMaxId ? 0 : unreadCount, true));
        }

        private boolean accept(long dialogId, long topicId) {
            if (posted && (dialogId == digest.postTo && topicId == digest.postTopic || controller.isPeerNoForwards(dialogId) || dialogId > 0 && controller.getUserFull(dialogId) == null)) {
                // not about itself, and what may not be copied, or perhaps may not, is not copied
                return false;
            }
            if (NekoConfig.aiSummarySkipMuted && !withMuted && (digest == null || digest.isAboutAll()) && controller.isDialogMuted(dialogId, topicId)) {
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

    /** @param id 0 for the place where the user is in the chat */
    static void openMessage(BaseFragment from, long dialogId, long topicId, int id) {
        var topic = topicId == 0 ? null : from.getMessagesController().getTopicsController().findTopic(-dialogId, topicId);
        if (topic != null && dialogId < 0) {
            ForumUtilities.openTopic(from, -dialogId, topic, id);
            return;
        }
        var args = new Bundle();
        args.putLong(dialogId > 0 ? "user_id" : "chat_id", Math.abs(dialogId));
        if (id != 0) {
            args.putInt("message_id", id);
        }
        if (from.getMessagesController().checkCanOpenChat(args, from)) {
            var chat = new ChatActivity(args);
            if (topic != null && topic.topicStartMessage != null) {
                // of a bot with topics
                ForumUtilities.applyTopic(chat, MessagesStorage.TopicKey.of(dialogId, topicId));
            }
            from.presentFragment(chat);
        }
    }

    /**
     * The links to the messages of a point: the time of each, and the day where it changes.
     *
     * @param now   the first link has no day if it is of today
     * @param label the name of the chat of a message when the points are about several chats, null for the time alone
     */
    static void appendTimes(SpannableStringBuilder text, List<SummaryPrompt.Entry> messages, int now, Function<SummaryPrompt.Entry, String> label, Consumer<SummaryPrompt.Entry> open) {
        appendTimes(text, messages, now, label, false, open);
    }

    /** @param timed every message has its time, also when they are from several chats: a label can be null for one of the chats then */
    static void appendTimes(SpannableStringBuilder text, List<SummaryPrompt.Entry> messages, int now, Function<SummaryPrompt.Entry, String> label, boolean timed, Consumer<SummaryPrompt.Entry> open) {
        var seen = new HashSet<String>();
        var chats = new HashSet<String>();
        for (var entry : messages) {
            chats.add(Digest.getKey(entry.dialogId, entry.topicId));
        }
        String lastDay = LocaleController.formatSmallDateChat(now);
        for (var entry : messages) {
            String time = formatClock(entry.date);
            String day = LocaleController.formatSmallDateChat(entry.date);
            if (!seen.add(label != null && !timed ? Digest.getKey(entry.dialogId, entry.topicId) : entry.dialogId + day + time)) {
                continue;
            }
            if (seen.size() > MAX_SHOWN_SOURCES) {
                // the rest are in the list
                text.append(" …");
                break;
            }
            // it does not break across lines
            time = day.equals(lastDay) ? time : day + " " + time;
            lastDay = day;
            String name = label == null ? null : label.apply(entry);
            if (name != null) {
                // several chats write about it at different times
                time = timed ? name + ", " + time : chats.size() == 1 ? name + " " + time : name;
            }
            time = time.replace(' ', '\u00A0');
            text.append(seen.size() == 1 ? "  " : ", ");
            int from = text.length();
            text.append(time);
            text.setSpan(new SummaryBottomSheet.ActionSpan(true, () -> open.accept(entry)), from, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    /** The messages of a point as a list: a tap on a row opens the message. One message is opened at once. */
    static void showSources(BaseFragment fragment, SummaryBottomSheet over, String point, List<SummaryPrompt.Entry> messages, boolean noforwards, int now, Function<SummaryPrompt.Entry, String> sender, Consumer<SummaryPrompt.Entry> open) {
        if (messages.size() == 1) {
            open.accept(messages.get(0));
            return;
        }
        var context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        var rows = new ArrayList<SourcesBottomSheet.Source>();
        for (var entry : messages) {
            rows.add(new SourcesBottomSheet.Source(sender.apply(entry), SummaryBottomSheet.getNameColor(fragment, entry.senderId), formatTime(entry.date, now), entry.body == null ? "" : entry.body.trim(), () -> open.accept(entry)));
        }
        over.showChild(new SourcesBottomSheet(context, fragment.getResourceProvider(), People.plain(point).replaceFirst("^[•\\-–—]\\s*", ""), rows, noforwards));
    }

    /** With the day if it is not today. */
    static String formatTime(int date, int now) {
        String day = LocaleController.formatSmallDateChat(date);
        return day.equals(LocaleController.formatSmallDateChat(now)) ? formatClock(date) : day + " " + formatClock(date);
    }

    /** The name of a chat for a link in the text. */
    static String getShortName(String title) {
        String name = SummaryPrompt.singleLine(title, 200).trim();
        if (name.codePointCount(0, name.length()) > MAX_LABEL_CHARS) {
            name = name.substring(0, name.offsetByCodePoints(0, MAX_LABEL_CHARS - 1)).trim() + "…";
        }
        return name;
    }

    /** The hour and the minute, without the seconds that the settings of the app can add. */
    public static String formatClock(int date) {
        return new SimpleDateFormat(LocaleController.is24HourFormat ? "HH:mm" : "h:mm a", LocaleController.getInstance().getCurrentLocale()).format(date * 1000L);
    }

    private static boolean isShown(BaseFragment fragment) {
        return fragment != null && fragment.getParentActivity() != null;
    }

    /** The messages of the chat, or of the topic, are on this screen. */
    static boolean isChat(BaseFragment fragment, long dialogId, long topicId) {
        return fragment instanceof ChatActivity chat && chat.getDialogId() == dialogId && chat.getChatMode() == 0 && (chat.isTopic ? chat.getTopicId() == topicId : !chat.isThreadChat());
    }

    /** The user is in this chat already, perhaps in a part of it: the comments of a post, or one topic when it is not known which. */
    static boolean isOnScreen(BaseFragment fragment, long dialogId, long topicId) {
        return fragment instanceof ChatActivity chat && chat.getDialogId() == dialogId && (topicId == 0 || !chat.isTopic || chat.getTopicId() == topicId);
    }

    static boolean checkReady(BaseFragment fragment, AiClient.Target target) {
        if (target.isReady()) {
            return true;
        }
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.AiSettings))
                .setMessage(target.getNotReadyText())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.Settings), (dialog, which) -> fragment.presentFragment(new NekoAiModelsActivity()))
                .create());
        return false;
    }

    /** The model for the type of this chat. Bots, Saved Messages and private messages to a channel count as private chats. */
    static AiClient.Target getTarget(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            return AiClient.getTarget(NekoConfig.AI_CHATS_PRIVATE);
        }
        if (dialogId == ALL_CHANNELS) {
            return AiClient.getTarget(NekoConfig.AI_CHATS_CHANNELS);
        }
        var chat = controller.getChat(-dialogId);
        if (ChatObject.isMonoForum(chat)) {
            return AiClient.getTarget(NekoConfig.AI_CHATS_PRIVATE);
        }
        return AiClient.getTarget(ChatObject.isChannelAndNotMegaGroup(chat) ? NekoConfig.AI_CHATS_CHANNELS : NekoConfig.AI_CHATS_GROUPS);
    }

    /** What to call a person: some names consist of blanks or signs only. */
    static String getPersonName(TLRPC.User user) {
        String name = UserObject.getUserName(user);
        if (People.isReadable(name)) {
            return name;
        }
        String username = UserObject.getPublicUsername(user);
        if (!TextUtils.isEmpty(username)) {
            return "@" + username;
        }
        String signs = name == null ? "" : People.getSigns(name);
        return LocaleController.getString(R.string.AiNoName) + (signs.isEmpty() ? "" : " «" + signs + "»");
    }

    /** After a restart of the app the people of a digest are only in the database. */
    static boolean hasProfile(BaseFragment from, long id) {
        var controller = from.getMessagesController();
        if (id > 0 && controller.getUser(id) == null) {
            controller.putUser(from.getMessagesStorage().getUserSync(id), true);
        } else if (id < 0 && controller.getChat(-id) == null) {
            controller.putChat(from.getMessagesStorage().getChatSync(-id), true);
        }
        return id > 0 ? controller.getUser(id) != null : controller.getChat(-id) != null;
    }

    static String getDialogTitle(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            var user = controller.getUser(dialogId);
            return user == null ? "" : getPersonName(user);
        }
        var chat = controller.getChat(-dialogId);
        return chat == null || chat.title == null ? "" : chat.title;
    }

    static String getDialogType(MessagesController controller, long dialogId) {
        if (dialogId > 0) {
            var user = controller.getUser(dialogId);
            return user != null && user.bot ? "bot" : "private chat";
        }
        return ChatObject.isChannelAndNotMegaGroup(controller.getChat(-dialogId)) ? "channel" : "group";
    }

    private static boolean hasMedia(TLRPC.Message message) {
        return !(message instanceof TLRPC.TL_messageService) && message.media != null && !(message.media instanceof TLRPC.TL_messageMediaEmpty) && !(message.media instanceof TLRPC.TL_messageMediaWebPage);
    }

    /** What is written in a message. The caption of self-destructing media is not shown before it is opened. */
    static String getText(TLRPC.Message message) {
        return message.message == null || hasMedia(message) && message.media.ttl_seconds != 0 ? "" : message.message.trim();
    }

    /** The text with the kind of the attachment, or what the message is if there is none; empty if this is not known. */
    static String getBody(MessageObject messageObject) {
        var message = messageObject.messageOwner;
        CharSequence described = messageObject.messageText;
        String text = getText(message);
        String body;
        if (message instanceof TLRPC.TL_messageService) {
            return TextUtils.isEmpty(described) ? "" : described.toString();
        } else if (message.rich_message != null) {
            // the usual text field of such a post is empty
            body = RichMessageText.of(message.rich_message);
        } else if (messageObject.isPoll()) {
            body = "[poll] " + AccountInstance.getInstance(messageObject.currentAccount).getMessageHelper().getMessagePlainText(messageObject) + (text.isEmpty() ? "" : "\n" + text);
        } else if (hasMedia(message)) {
            String media = TextUtils.isEmpty(described) || TextUtils.equals(described, text) ? "media" : described.toString();
            body = "[" + media + "]" + (text.isEmpty() ? "" : " " + text);
        } else {
            body = text;
        }
        // a kind of message this code does not know: at least what the list of chats shows for it
        return body.isEmpty() && described != null ? described.toString().trim() : body;
    }

    /**
     * A message as a line of a prompt, null if nothing is known to say about it. Any thread.
     *
     * @param users the ones that came with the message, the others are taken from the cache
     */
    static SummaryPrompt.Entry createEntry(int account, long dialogId, long topicId, MessageObject messageObject, HashMap<Long, TLRPC.User> users, HashMap<Long, TLRPC.Chat> chats) {
        var message = messageObject.messageOwner;
        boolean service = message instanceof TLRPC.TL_messageService;
        String body = getBody(messageObject);
        if (body.isEmpty()) {
            return null;
        }
        if (message.fwd_from != null) {
            body = "[forwarded] " + body;
        }
        var entry = new SummaryPrompt.Entry();
        entry.id = message.id;
        entry.dialogId = dialogId;
        entry.topicId = topicId;
        entry.date = message.date;
        entry.replyToId = getReplyToId(message);
        entry.senderId = getSenderId(account, dialogId, message);
        entry.sender = findSenderName(MessagesController.getInstance(account), entry.senderId, users, chats);
        entry.own = message.out || entry.senderId == UserConfig.getInstance(account).getClientUserId();
        // set by the server for mentions of the user and for replies to them
        entry.toUser = message.mentioned;
        entry.body = body;
        entry.service = service;
        entry.context = NekoConfig.aiSummarySkipPosts && !service && messageObject.isForwardedChannelPost();
        entry.albumId = message.grouped_id;
        entry.captioned = !getText(message).isEmpty();
        entry.views = message.views;
        entry.forwards = message.forwards;
        entry.reactions = countReactions(message);
        entry.replies = message.replies == null ? 0 : message.replies.replies;
        return entry;
    }

    private static int countReactions(TLRPC.Message message) {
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

    static int getReplyToId(TLRPC.Message message) {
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

    private static long getSenderId(int account, long dialogId, TLRPC.Message message) {
        long fromId = MessageObject.getFromChatId(message);
        if (fromId == 0) {
            fromId = message.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
        }
        return fromId;
    }

    private static String findSenderName(MessagesController controller, long fromId, HashMap<Long, TLRPC.User> users, HashMap<Long, TLRPC.Chat> chats) {
        String name = null;
        if (fromId > 0) {
            var user = users.get(fromId);
            if (user == null) {
                user = controller.getUser(fromId);
            }
            if (user != null) {
                name = getPersonName(user);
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

    /** One question to one model. */
    private static class Part {
        final AiClient.Target target;
        final String system;
        // null when it is not needed any more
        String user;
        final SummaryPrompt.Result prompt;
        private final String told;
        private final String after;
        // what the prompt was made of, null when it is not needed any more
        private List<SummaryPrompt.Chat> chats;
        // the model whose content filter has not let these messages through
        AiClient.Target blockedBy;
        String answer;
        boolean cut;
        // who has answered: after a restart of the app the settings can name another one
        String model;
        // the headings are topics and not chats
        boolean byTopics;
        // the messages do not fit into one question: they are read in groups, and it is asked about the notes; or null
        GroupReader reader;
        // what day and hour it is, a part of the question
        private String clock = "";
        // the next question can be about the same messages
        private boolean again;

        /**
         * @param told  comes before the messages
         * @param after comes after them
         */
        Part(AiClient.Target target, String system, String told, String after, SummaryPrompt.Result prompt, List<SummaryPrompt.Chat> chats) {
            this.target = target;
            this.model = target.key;
            this.system = system;
            this.told = told;
            this.after = after;
            this.user = told + prompt.text + after;
            this.prompt = prompt;
            this.chats = chats;
        }

        /** @param told not for the groups: what comes before the notes */
        Part(AiClient.Target target, String system, String told, String after, GroupReader reader) {
            this(target, system, told, after, MessageGroups.join(reader.groups), null);
            this.reader = reader;
            user = null;
        }

        /** The question about what the groups have given. Those that nobody has read are not a part of the answer. */
        void putNotes() {
            int room = getRoom(target);
            user = told + reader.write(room) + after;
            prompt.included.clear();
            for (var group : reader.getRead()) {
                prompt.included.addAll(group.included);
            }
        }

        Part with(String clock, boolean again) {
            this.clock = clock;
            this.again = again;
            return this;
        }

        /** What is asked, to know the same question again: also a minute later. */
        String getQuestion() {
            String question = system + "\n" + (reader != null ? told + reader.getKey() + after : user);
            return clock.isEmpty() ? question : question.replace(clock, "");
        }

        /** How much of {@link #user} comes again with the next question, see AiProtocol.buildRequest. */
        int getStable() {
            return again && reader == null ? told.length() + prompt.text.length() : 0;
        }

        /** The same question to another model on the phone, in halves if it is too long for that one. */
        ArrayList<Part> to(AiClient.Target other) {
            int room = getRoom(other);
            var parts = new ArrayList<Part>();
            if (SummaryPrompt.estimateTokens(prompt.text) > room) {
                parts = halve(other, room);
            }
            if (parts.isEmpty()) {
                parts.add(new Part(other, system, told, after, prompt, chats).with(clock, again));
            }
            for (var part : parts) {
                part.blockedBy = target;
                part.byTopics = byTopics;
            }
            return parts;
        }

        /** Empty if there are too few messages. */
        ArrayList<Part> halve() {
            return halve(target, getRoom(target));
        }

        private int getRoom(AiClient.Target target) {
            return UnreadSummaryHelper.getRoom(target, system, told + after);
        }

        private ArrayList<Part> halve(AiClient.Target target, int maxTokens) {
            var limits = new SummaryPrompt.Limits(Integer.MAX_VALUE, maxTokens, DEVICE_CHATS_PER_PROMPT, 1, true);
            var parts = new ArrayList<Part>();
            for (var half : SummaryPrompt.halve(prompt, chats, TimeZone.getDefault(), limits)) {
                var part = new Part(target, system, told, after, half, chats).with(clock, again);
                part.byTopics = byTopics;
                parts.add(part);
            }
            return parts;
        }

        void release() {
            user = null;
            chats = null;
            reader = null;
            prompt.text = null;
        }
    }

    /** How many tokens the messages may take in a prompt together with these texts, 0 without a limit. */
    private static int getRoom(AiClient.Target target, String system, String texts) {
        int maxTokens = target.getMaxPromptTokens();
        return maxTokens == 0 ? 0 : Math.max(MIN_PROMPT_TOKENS, maxTokens - SummaryPrompt.estimateTokens(system) - SummaryPrompt.estimateTokens(texts) - PROMPT_TEMPLATE_TOKENS);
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

        String partError;
        // the limit of the ChatGPT plan is used up
        boolean planLimit;
        // what is missing in it, told as long as it is shown
        String warning = "";
        // from when to when nobody has read the messages, in pairs, and why
        final ArrayList<int[]> unread = new ArrayList<>();
        String unreadError = "";
        // the messages that a content filter has stopped, and whose filter it was
        int lost;
        String lostBy = "";
        // told by a note of its own if there is anything else to show
        String blockedError;
        // models that take no more questions for now
        final HashSet<String> refused = new HashSet<>();
        // how often a model has refused the text as too long
        final HashMap<String, Integer> shortened = new HashMap<>();
        // more questions than planned because of a content filter
        int halved;

        boolean isAnswered() {
            for (var part : parts) {
                if (part.answer != null) {
                    return true;
                }
            }
            return false;
        }

        boolean isCut() {
            for (var part : parts) {
                if (part.cut) {
                    return true;
                }
            }
            return false;
        }

        String getError() {
            return partError != null ? partError : blockedError;
        }
    }

    /** What the user asks about the messages of the summary. */
    private static class Question extends Portion {
        final String text;
        // what is being done, null at the end
        String status;
        String error;
        String note = "";
        // in the whole chat, null for a question about the messages of the summary
        MessageSearch search;
        // in all the topics and not only in the one that is open
        boolean everywhere;
        // the web is asked and not the messages: whom the user has sent the text to, null otherwise
        AiClient.Target web;
        // goes with it, empty if the user does not want that
        String webTown = "";
        String webAnswer;
        List<AiProtocol.Source> webSources = Collections.emptyList();
        // the time that is searched, null for all of it
        Period period;
        int from;
        // the user has chosen it for this question: what the question says about the time does not count
        boolean timed;
        // it is asked once more: the answer that was there stays until this one comes
        Question previous;
        // why it could not be asked once more
        String failure = "";
        // the models that have got it, also if they have not found anything
        final Set<String> askedOf = new HashSet<>();
        // of the found messages by their ids, see SummaryPrompt.keepBest
        Map<Integer, Integer> ranks = Collections.emptyMap();
        // what the models have got in all the rounds of the search
        private int read;
        // the messages of the groups apart, and the groups that they are from
        private int groupsRead;
        final Set<String> groupTitles = new LinkedHashSet<>();
        private int readFrom;
        private int readTo;

        Question(String text) {
            this.text = text;
        }

        /** Posts of all the channels, there can be more than the model has read. */
        List<PostSearch.Post> getPosts() {
            return search instanceof PostSearch posts ? posts.getPosts() : Collections.emptyList();
        }

        /** The same one again. */
        Question copy() {
            var copy = new Question(text);
            // for the kind of it, asking makes another one
            copy.search = search;
            copy.everywhere = everywhere;
            copy.web = web;
            copy.webTown = webTown;
            copy.period = period;
            copy.timed = timed;
            copy.previous = error == null ? this : null;
            return copy;
        }

        /** For another try. */
        void clear() {
            groups.clear();
            parts.clear();
            error = null;
            note = "";
            // of an earlier try, and a new search can find nothing at all
            partError = null;
            blockedError = null;
            planLimit = false;
        }

        /** At the end of a round. Of the groups only what a model has answered about: another one can have failed. */
        void addRead() {
            var chats = new HashSet<Long>();
            for (var part : parts) {
                for (var entry : part.answer == null ? Collections.<SummaryPrompt.Entry>emptyList() : part.prompt.included) {
                    if (entry.alias != null) {
                        chats.add(entry.dialogId);
                        groupsRead++;
                    }
                }
            }
            for (var sources : groups.values()) {
                for (var source : sources) {
                    if (chats.contains(source.dialogId)) {
                        groupTitles.add(source.title);
                    }
                }
            }
            if (count > 0) {
                readFrom = read == 0 ? super.from : Math.min(readFrom, super.from);
                readTo = Math.max(readTo, to);
                read += count;
                count = 0;
            }
        }

        /** The messages are there, only the model has not answered. */
        boolean canRepeat() {
            for (var part : parts) {
                if (part.answer == null && (part.user != null || part.reader != null)) {
                    return error != null;
                }
            }
            return false;
        }

        /** The answers stay. */
        void release() {
            for (var part : parts) {
                part.release();
            }
            groups.clear();
            ranks = Collections.emptyMap();
            if (search != null) {
                search.release();
            }
        }

        /** The answers that say something. */
        ArrayList<Part> getFound() {
            var found = new ArrayList<Part>();
            for (var part : parts) {
                if (part.answer != null && !AiPrompts.isNoAnswer(part.answer)) {
                    found.add(part);
                }
            }
            return found;
        }
    }

    private static class Job implements AiWindow.Owner {
        // null while there is no view: the summary is kept without a window, or the window is folded
        private BaseFragment fragment;
        private Starter starter;
        private final int account;
        private final String key;
        private final ArrayList<Source> sources;
        private final CharSequence title;
        private final int kind;
        private final boolean skippedChats;
        // chosen, but not loaded by the application yet
        private int missingChats;

        // null if there is no window, open or folded: the summary is kept, or made in the background
        private AiWindow window;
        // what has come while it was folded, see present; -1 if nothing has
        private int unseen = -1;
        // the settings can have changed since the last work began
        private boolean opened;
        private int generation;
        private int sourceIndex;
        // several chats at once
        private int loading;
        private final Set<Integer> tokens = new HashSet<>();
        private AiClient.Task aiTask;
        // the one that is at work now
        private GroupReader reader;
        private VoiceReader voiceReader;
        // voice messages of this portion without a text
        private int lostVoices;
        // chats of a digest that could not be loaded
        private int failedSources;
        private String lastError;

        private final ArrayList<Portion> shown = new ArrayList<>();
        // a failed AI request is repeated without loading the messages again
        private Portion portion;
        private final ArrayList<Question> questions = new ArrayList<>();
        // the question that is being answered, it is the portion then
        private Question asking;
        // the portion of the summary meanwhile
        private Portion suspended;
        // why there are no older messages in the summary, and what the button does then
        private String presentedError;
        private Runnable presentedRetry;
        private boolean recent;
        private String selfName = "";
        // its limit can be saved in the settings
        private AiClient.Target limited;
        // the answer to a tap on this, told once
        private boolean limitSaved;
        private String subtitle = "";
        // about the summary, the end of it tells this
        private String note = "";
        // what has not worked, under the summary all the time
        private String warning = "";
        // answers from before this moment are not taken from the cache
        private long notBefore;
        private long finishedAt;
        // what the kept summary shows: an unfinished portion has changed the others already
        private String shownSubtitle = "";
        private String shownNote = "";
        private String shownWarning = "";
        private int shownScroll;
        private int madeAt;
        private boolean noforwards;
        // the window closes to show a message in another chat
        private boolean leaves;
        // it has closed to show a message in the same chat
        private boolean left;
        // of a digest that is made without a window
        private BackgroundCallback background;
        private String notReady;
        // null if the user has asked for the summary
        private Digest digest;
        // the time that it is about, null for the unread messages; of the questions the time that is searched
        private Period period;
        // the period is not from the settings of the digest
        private boolean once;
        // the posts of the digest are found by words
        private boolean found;
        // see MessageSearch, the search itself is gone when they are told
        private MessageSearch.Count foundCount;
        private boolean foundCut;
        // see summarizeInBackground
        private int delay;
        // in a row from the beginning
        private int emptyPortions;
        // the only thing that it is about
        private String query = "";
        private MessageSearch search;

        Job(BaseFragment fragment, String key, ArrayList<Source> sources, CharSequence title, int kind, boolean skippedChats) {
            this(fragment.getCurrentAccount(), key, sources, title, kind, skippedChats);
            this.fragment = fragment;
        }

        Job(int account, String key, ArrayList<Source> sources, CharSequence title, int kind, boolean skippedChats) {
            this.account = account;
            this.key = key;
            this.sources = sources;
            this.title = title;
            this.kind = kind;
            this.skippedChats = skippedChats;
        }

        void setDigest(Digest digest) {
            this.digest = digest;
            if (digest != null) {
                found = digest.isSearch();
                query = digest.query;
            }
        }

        void setPeriod(Period period, boolean once) {
            this.period = period;
            this.once = once;
        }

        /** The title together with the time. */
        private String getFullTitle() {
            String name = title == null ? "" : title.toString();
            return period == null ? name : name + " · " + PeriodPicker.describe(period);
        }

        void openQuestions() {
            var self = UserConfig.getInstance(account).getCurrentUser();
            selfName = self == null ? "" : getPersonName(self);
            noforwards = MessagesController.getInstance(account).isPeerNoForwards(sources.get(0).dialogId);
            subtitle = shownSubtitle = getFullTitle();
            if (show()) {
                present(null, null, -1);
                window.getView().focusAsk();
            }
        }

        void start(Starter starter, boolean again) {
            this.starter = starter;
            // the one about the same thing gives its place to this one
            AiTabs.close(window -> window.key.equals(getKey(account, key)));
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

        /** @param notReady why some of the chats are left out, or null */
        void runInBackground(String notReady, BackgroundCallback callback) {
            this.notReady = notReady;
            background = callback;
            var controller = MessagesController.getInstance(account);
            for (var source : sources) {
                noforwards |= controller.isPeerNoForwards(source.dialogId);
            }
            run();
        }

        void cancelInBackground() {
            background = null;
            cancel();
        }

        private void finishInBackground(String error) {
            var callback = background;
            background = null;
            if (callback == null) {
                return;
            }
            if (shown.isEmpty()) {
                callback.onResult(null, error, false, null);
                return;
            }
            boolean hidden = false;
            for (var source : sources) {
                hidden |= DailyDigest.hidesPreview(account, source.dialogId);
            }
            var text = new StringBuilder();
            for (var portion : shown) {
                for (var part : portion.parts) {
                    if (!TextUtils.isEmpty(part.answer)) {
                        text.append(text.length() == 0 ? "" : "\n\n").append(MessageMarks.plain(part.answer).trim());
                    }
                }
            }
            callback.onResult(text.toString(), null, hidden, digest.isPosted() ? getPost() : null);
        }

        /** The finished summary as a post: its links lead to the messages in the chats. */
        private DigestPost getPost() {
            var post = new DigestPost(title + " · " + LocaleController.getInstance().getFormatterDayMonth().format(madeAt * 1000L), digest.getHashtags(), this::isKnownLink);
            for (var source : sources) {
                if (source.newestId > 0) {
                    post.reached.put(Digest.getKey(source.dialogId, source.topicId), source.newestId);
                }
            }
            for (var portion : shown) {
                for (var part : portion.parts) {
                    if (part.answer == null) {
                        continue;
                    }
                    var entries = new HashMap<Integer, SummaryPrompt.Entry>();
                    for (var entry : part.prompt.included) {
                        entries.put(entry.number, entry);
                    }
                    entries.remove(0);
                    for (var line : part.byTopics ? MessageMarks.parseTopics(part.answer, entries.keySet()) : MessageMarks.parse(part.answer, entries.keySet(), Collections.emptySet()).rest) {
                        var links = new ArrayList<DigestPost.Piece>();
                        var pictures = new ArrayList<TLRPC.Photo>();
                        var chats = new HashSet<String>();
                        for (int number : line.sources) {
                            var entry = entries.get(number);
                            // the points of a topic come from many chats: their names tell more than the time
                            if (links.size() < MAX_SHOWN_SOURCES && (!part.byTopics || chats.add(Digest.getKey(entry.dialogId, entry.topicId)))) {
                                links.add(new DigestPost.Piece(part.byTopics ? AiLinks.disarm(getLabel(entry), url -> false) : formatTime(entry), false, getLink(entry)));
                            }
                            addPictures(entry, pictures);
                        }
                        post.add(People.bold(line.text), links, pictures);
                    }
                }
            }
            return post;
        }

        /** Any other link is a mistake of the model, or a trick of a message. */
        private boolean isKnownLink(String url) {
            var portions = new ArrayList<Portion>(shown);
            for (var question : questions) {
                portions.add(question);
                if (question.previous != null) {
                    portions.add(question.previous);
                }
                for (var source : question.webSources) {
                    // the provider names the page: the model alone cannot make a link
                    if (AiLinks.isKnown(url, source.url)) {
                        return true;
                    }
                }
            }
            for (var portion : portions) {
                for (var part : portion.parts) {
                    for (var entry : part.prompt.included) {
                        if (entry.body != null && AiLinks.isKnown(url, entry.body)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /** The photos of the message, or of the album. */
        private void addPictures(SummaryPrompt.Entry entry, ArrayList<TLRPC.Photo> pictures) {
            for (var source : sources) {
                if (source.dialogId != entry.dialogId || source.topicId != entry.topicId) {
                    continue;
                }
                for (var picture : source.pictures) {
                    if (entry.albumId == 0 ? picture.messageId == entry.id : picture.albumId == entry.albumId) {
                        pictures.add(picture.photo);
                    }
                }
            }
        }

        /** A link that works for everybody who is in the chat. A private chat and a small group have none, only the app itself opens them for the user. */
        private String getLink(SummaryPrompt.Entry entry) {
            var controller = MessagesController.getInstance(account);
            var chat = controller.getChat(-entry.dialogId);
            if (!ChatObject.isChannel(chat)) {
                long self = UserConfig.getInstance(account).getClientUserId();
                return digest.postTo != self ? null : "tg://openmessage?" + (entry.dialogId > 0 ? "user_id=" : "chat_id=") + Math.abs(entry.dialogId) + "&message_id=" + entry.id + "&account_user_id=" + self;
            }
            String name = ChatObject.getPublicUsername(chat);
            return "https://" + controller.linkPrefix + "/" + (TextUtils.isEmpty(name) ? "c/" + chat.id : name) + (entry.topicId == 0 ? "" : "/" + entry.topicId) + "/" + entry.id;
        }

        /** Of a finished summary, without the questions about it. */
        JSONObject write() throws JSONException {
            var chats = new JSONArray();
            for (var source : sources) {
                chats.put(new JSONObject()
                        .put("dialogId", source.dialogId)
                        .put("topicId", source.topicId)
                        .put("title", source.title)
                        .put("type", source.type)
                        .put("minId", source.minId)
                        .put("limit", source.maxMessages)
                        .put("total", source.total)
                        .put("limitIsCount", source.limitIsCount)
                        .put("offsetId", source.offsetId)
                        .put("counted", source.counted)
                        .put("done", source.done)
                        .put("newestId", source.newestId)
                        .put("from", source.from)
                        .put("to", source.to));
            }
            var portions = new JSONArray();
            for (var portion : shown) {
                var parts = new JSONArray();
                for (var part : portion.parts) {
                    if (part.answer == null) {
                        continue;
                    }
                    var entries = new JSONArray();
                    for (var entry : part.prompt.included) {
                        entries.put(EntryJson.write(entry));
                    }
                    parts.put(new JSONObject().put("answer", part.answer).put("model", part.model).put("byTopics", part.byTopics).put("entries", entries));
                }
                portions.put(new JSONObject().put("from", portion.from).put("to", portion.to).put("count", portion.count).put("warning", portion.warning).put("lost", portion.lost).put("lostBy", portion.lostBy).put("planLimit", portion.planLimit).put("parts", parts));
            }
            return new JSONObject()
                    .put("key", getKey(account, key))
                    .put("time", System.currentTimeMillis())
                    .put("madeAt", madeAt)
                    .put("title", title.toString())
                    .put("selfName", selfName)
                    .put("subtitle", shownSubtitle)
                    .put("note", shownNote)
                    .put("warning", shownWarning)
                    .put("skippedChats", skippedChats)
                    .put("noforwards", noforwards)
                    .put("period", period == null ? "" : period.write())
                    .put("chats", chats)
                    .put("portions", portions);
        }

        /** Null if it is too old. */
        static Job read(int account, String key, JSONObject json) throws JSONException {
            long age = Math.max(0, System.currentTimeMillis() - json.getLong("time"));
            if (age >= KEEP_MS) {
                return null;
            }
            var controller = MessagesController.getInstance(account);
            var sources = new ArrayList<Source>();
            var chats = json.getJSONArray("chats");
            for (int i = 0; i < chats.length(); i++) {
                var chat = chats.getJSONObject(i);
                long dialogId = chat.getLong("dialogId");
                // the model can be another one by now
                var source = new Source(getTarget(controller, dialogId), dialogId, chat.getLong("topicId"), chat.getString("title"), chat.getString("type"),
                        chat.getInt("minId"), chat.getInt("limit"), chat.getInt("total"), chat.getBoolean("limitIsCount"));
                source.offsetId = chat.getInt("offsetId");
                source.counted = chat.getInt("counted");
                source.done = chat.getBoolean("done");
                source.newestId = chat.getInt("newestId");
                sources.add(source.during(chat.optInt("from"), chat.optInt("to")));
            }
            var job = new Job(account, key, sources, json.getString("title"), KIND_DIGEST, json.getBoolean("skippedChats"));
            var portions = json.getJSONArray("portions");
            for (int i = 0; i < portions.length(); i++) {
                var saved = portions.getJSONObject(i);
                var portion = new Portion();
                portion.from = saved.getInt("from");
                portion.to = saved.getInt("to");
                portion.count = saved.getInt("count");
                portion.warning = saved.optString("warning");
                portion.lost = saved.optInt("lost");
                portion.lostBy = saved.optString("lostBy");
                portion.planLimit = saved.optBoolean("planLimit");
                var parts = saved.getJSONArray("parts");
                for (int j = 0; j < parts.length(); j++) {
                    var prompt = new SummaryPrompt.Result();
                    var entries = parts.getJSONObject(j).getJSONArray("entries");
                    for (int k = 0; k < entries.length(); k++) {
                        prompt.included.add(EntryJson.read(entries.getJSONObject(k)));
                    }
                    if (prompt.included.isEmpty()) {
                        continue;
                    }
                    var part = new Part(getTarget(controller, prompt.included.get(0).dialogId), "", "", "", prompt, null);
                    part.answer = parts.getJSONObject(j).getString("answer");
                    part.model = parts.getJSONObject(j).getString("model");
                    part.byTopics = parts.getJSONObject(j).optBoolean("byTopics");
                    part.release();
                    portion.parts.add(part);
                }
                if (portion.isAnswered()) {
                    job.shown.add(portion);
                }
            }
            if (job.shown.isEmpty()) {
                return null;
            }
            job.selfName = json.getString("selfName");
            job.shownSubtitle = json.getString("subtitle");
            job.shownNote = json.getString("note");
            job.shownWarning = json.optString("warning");
            job.noforwards = json.getBoolean("noforwards");
            job.period = Period.read(json.optString("period"));
            job.madeAt = json.getInt("madeAt");
            // the clock of the phone has started again if it was restarted
            job.finishedAt = Math.max(1, SystemClock.elapsedRealtime() - age);
            return job;
        }

        /** Shows the finished summary as it was left. */
        boolean reopen(BaseFragment fragment, Starter starter) {
            if (window != null && !window.isOpen()) {
                if (!window.open(fragment)) {
                    return false;
                }
                left = false;
                // the one of the screen knows more
                this.starter = starter;
                return true;
            }
            closeWindow();
            this.fragment = fragment;
            this.starter = starter;
            left = false;
            subtitle = shownSubtitle;
            note = shownNote;
            warning = shownWarning;
            int scroll = shownScroll;
            if (!show()) {
                return false;
            }
            window.setSubtitle(subtitle);
            present(null, null, -1);
            if (scroll > 0) {
                window.getView().setTextScroll(scroll);
            }
            return true;
        }

        boolean isOpen() {
            return window != null && window.isOpen();
        }

        private int getHeading() {
            return kind != KIND_QUESTIONS ? R.string.AiSummary : isAboutChannels() ? getFindTitle() : sources.get(0).topicId != 0 ? R.string.AiAskTopic : R.string.AiAskChat;
        }

        /** The questions are not about one chat. */
        private boolean isAboutChannels() {
            return sources.get(0).dialogId == ALL_CHANNELS;
        }

        private boolean show() {
            // there are questions in every window, and the first of them comes later
            ExchangeRates.refresh();
            unseen = -1;
            window = new AiWindow(this, account, getKey(account, key), LocaleController.getString(getHeading()), getFullTitle(), noforwards);
            if (window.show(fragment)) {
                return true;
            }
            window = null;
            fragment = null;
            starter = null;
            return false;
        }

        @Override
        public SummaryBottomSheet create(BaseFragment fragment) {
            this.fragment = fragment;
            opened = true;
            left = false;
            var chat = getChat();
            // a forum can show all its topics where one of them was
            if (chat != null && chat.getTopicId() == (kind == KIND_TOPICS ? 0 : sources.get(0).topicId)) {
                starter = chat.getSummaryStarter();
            }
            var created = new SummaryBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(getHeading()), getFullTitle());
            created.setNoforwards(noforwards);
            created.setOnAgain(kind == KIND_QUESTIONS ? null : () -> restart(0), () -> !questions.isEmpty());
            created.setOnPeriod(this::pickPeriod);
            // a digest is about many of them, and so are the questions about all the channels
            boolean one = kind != KIND_DIGEST && !isAboutChannels();
            long topicId = kind == KIND_TOPICS ? 0 : sources.get(0).topicId;
            created.setOnOpenChat(one && !isChat(fragment, sources.get(0).dialogId, topicId) ? () -> UnreadSummaryHelper.openMessage(fragment, sources.get(0).dialogId, topicId, 0) : null);
            created.setOnStop(this::stop);
            created.setOnAsk(LocaleController.getString(kind != KIND_QUESTIONS ? R.string.AiAskHint : isAboutChannels() ? R.string.AiFindPostsHint : R.string.AiAskChatHint), this::ask);
            created.setOnClear(this::clearQuestions, this::canClear);
            created.setKnownLinks(this::isKnownLink);
            return created;
        }

        @Override
        public boolean isEmpty() {
            return shown.isEmpty() && questions.isEmpty();
        }

        @Override
        public void onFolded() {
            var chat = fragment instanceof ChatActivity activity ? activity : null;
            fragment = null;
            leaves = false;
            if (kind == KIND_CHAT || kind == KIND_TOPICS) {
                // the one of the screen would hold it
                starter = ofChat(sources.get(0).dialogId, kind == KIND_TOPICS ? 0 : sources.get(0).topicId, title);
            }
            if (chat != null) {
                chat.updateUnreadSummaryButton(true);
            }
        }

        /** A kept summary must not hold the screen. */
        @Override
        public void onClosed() {
            var closed = window;
            cancel();
            if (asking != null) {
                // the question stays, with a link to ask it again
                var question = asking;
                question.error = LocaleController.getString(R.string.AiAskStopped);
                endQuestion();
                restore(question);
            }
            for (var question : questions) {
                question.release();
            }
            shownScroll = closed.getTextScroll();
            if (finishedAt > 0 && (leaves || closed.isLinkOpened())) {
                var from = fragment;
                var by = starter;
                watchLeaving(from, new Returning() {
                    @Override
                    public boolean isOpen() {
                        return window != null;
                    }

                    @Override
                    public boolean reopen() {
                        return Job.this.reopen(from, by);
                    }
                });
            }
            leaves = false;
            left = false;
            // a folded one has no screen, but the chat that is there can have the button as the way back to it
            var on = fragment != null ? fragment : LaunchActivity.getLastFragment();
            var chat = on instanceof ChatActivity activity ? activity : null;
            window = null;
            fragment = null;
            starter = null;
            if (chat != null) {
                chat.updateUnreadSummaryButton(true);
            }
        }

        /** Another time for a new summary, or for the next questions. */
        private void pickPeriod() {
            var context = fragment == null ? null : fragment.getParentActivity();
            if (context == null) {
                return;
            }
            if (kind == KIND_QUESTIONS) {
                var picker = new PeriodPicker(context, fragment.getResourceProvider(), chosen -> {
                    period = chosen;
                    subtitle = shownSubtitle = getFullTitle();
                    if (window == null) {
                        return;
                    }
                    window.setSubtitle(subtitle);
                    if (asking == null) {
                        present(null, null, -1);
                    }
                }).setUsual(LocaleController.getString(R.string.AiPeriodAll)).setCurrent(period);
                window.getView().setChild(picker::close);
                picker.show();
                return;
            }
            var usual = digest == null ? null : digest.getPeriod();
            String name = usual != null ? PeriodPicker.describeAlone(usual) : LocaleController.getString(found ? R.string.AiPeriodAll : R.string.AiPeriodUnread);
            var view = window.getView();
            view.setChild(UnreadSummaryHelper.pickPeriod(fragment, once ? key.substring(0, key.length() - PERIOD_KEY.length()) : key, name, once ? period : null, this::closeWindow, starter)::close);
        }

        /** The user does not wait for what is loading below the text. */
        private void stop() {
            cancel();
            if (asking != null) {
                fail(LocaleController.getString(R.string.AiAskStopped), null);
                return;
            }
            subtitle = shownSubtitle;
            note = shownNote;
            warning = shownWarning;
            window.setSubtitle(subtitle);
            present(null, null, -1);
        }

        private void closeWindow() {
            if (window != null) {
                window.close();
            }
        }

        /** Something else is shown instead: the window waits in the bar, or it closes and the summary is kept. */
        private void hideWindow() {
            if (window != null) {
                window.hide();
            }
        }

        private void restart(int afterId) {
            var current = starter;
            var on = fragment;
            if (on == null) {
                return;
            }
            closeWindow();
            if (current != null) {
                current.start(on, afterId, afterId == 0, once ? period : null);
            }
        }

        /** There are messages after the ones in the summary. */
        private boolean isOutdated(Source source) {
            return source.newestId > 0 && getTopIncomingId(MessagesController.getInstance(account), source.dialogId, source.topicId) > source.newestId;
        }

        private int getNewerCount() {
            var source = sources.get(0);
            return kind == KIND_CHAT && isOutdated(source) ? getUnreadAfter(MessagesController.getInstance(account), source.dialogId, source.topicId, source.newestId) : 0;
        }

        /** What to do with the messages that came after the summary, null if there are none. */
        private CharSequence getNewer() {
            if (kind == KIND_QUESTIONS || starter == null || found || period != null && !period.goesOn()) {
                // about a time that is over, or not about everything
                return null;
            }
            boolean outdated = false;
            for (var source : sources) {
                outdated |= isOutdated(source);
            }
            if (!outdated) {
                return null;
            }
            var source = sources.get(0);
            int count = getNewerCount();
            var text = new SpannableStringBuilder(count > 0 ? LocaleController.formatString(R.string.AiSummaryNewerCount, count) : LocaleController.getString(R.string.AiSummaryNewer)).append("\n");
            if (kind == KIND_CHAT && period == null) {
                SummaryBottomSheet.appendAction(text, R.string.AiSummaryNewerOnly, () -> restart(source.newestId));
                text.append("     ");
            }
            SummaryBottomSheet.appendAction(text, R.string.AiSummaryNewerAll, window.getView()::again);
            text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), TextUtils.indexOf(text, '\n'), text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return text;
        }

        /**
         * What comes next goes to the models that the settings name now, also in a window that was folded for a long time.
         *
         * @return they are not the ones that it began with
         */
        private boolean renewTargets() {
            boolean changed = false;
            if (opened) {
                opened = false;
                for (var source : sources) {
                    var target = getTarget(MessagesController.getInstance(account), source.dialogId);
                    changed |= !target.isSame(source.target);
                    source.target = target;
                }
            }
            if (changed) {
                // what was made for the old models would go to them when it is tried again
                for (var question : questions) {
                    question.release();
                }
                if (presentedError != null && !shown.isEmpty()) {
                    presentedRetry = this::loadPortion;
                }
            }
            return changed;
        }

        /** From the beginning. */
        private void run() {
            renewTargets();
            shown.clear();
            questions.clear();
            emptyPortions = 0;
            failedSources = 0;
            recent = false;
            foundCount = null;
            foundCut = false;
            if (found) {
                findPosts();
                return;
            }
            for (var source : sources) {
                source.offsetId = 0;
                source.counted = 0;
                source.done = false;
            }
            loadPortion();
        }

        /** A digest about one thing in all the channels begins with a search for the posts. */
        private void findPosts() {
            cancel();
            lastError = null;
            showProgress(LocaleController.getString(R.string.AiAskPlanning));
            var controller = MessagesController.getInstance(account);
            var target = sources.get(0).target;
            boolean posted = background != null && digest.isPosted();
            int from = period == null ? 0 : period.getStart(ConnectionsManager.getInstance(account).getCurrentTime()) - delay;
            var posts = new PostSearch(account, target, query, "", from, period == null ? 0 : period.to(), new MessageSearch.Listener() {
                @Override
                public void onProgress(String status) {
                    showProgress(status);
                }

                @Override
                public void onFound(TLRPC.messages_Messages result, Map<Integer, Integer> ranks) {
                    foundCount = search == null ? null : search.getCount();
                    foundCut = search != null && search.isCut();
                    readPosts(target, result, read -> {
                        if (!read.isEmpty()) {
                            sources.clear();
                            sources.addAll(read);
                        }
                        summarize();
                    });
                }

                @Override
                public void onFailed(Throwable error, String message) {
                    portion = new Portion();
                    portion.planLimit = error instanceof ChatGptClient.LimitException;
                    fail(message, Job.this::run);
                }
            }).forDigest(getMaxGroups(target), message -> {
                long dialogId = MessageObject.getDialogId(message);
                var dialog = controller.dialogs_dict.get(dialogId);
                // not from the archive, not about other digests, and what may not be copied is not copied
                return (dialog == null || dialog.folder_id == 0) && !DailyDigest.hasPosts(account, dialogId) && !(posted && (message.id <= digest.getReached(dialogId, 0) || message.noforwards || controller.isPeerNoForwards(dialogId)));
            });
            if (digest.id != Digest.ONCE || digest.timed || once) {
                // it has a time of its own, and what it is about can be on other days: "where to go at the weekend"
                posts.ignoreTime();
            }
            search = posts;
            posts.find();
        }

        private void loadPortion() {
            cancel();
            renewTargets();
            // one that has failed before has nothing to do with it
            portion = null;
            sourceIndex = 0;
            lastError = null;
            for (var source : sources) {
                source.startPortion();
                source.failed = false;
            }
            showProgress(LocaleController.getString(R.string.AiSummaryLoadingMessages));
            fetchSources();
        }

        private void showProgress(String status) {
            if (window == null) {
                return;
            }
            if (asking != null) {
                boolean first = asking.status == null;
                String last = asking.status;
                asking.status = status;
                if (first || !window.replaceText(last, status)) {
                    present(presentedError, presentedRetry, first ? getPosition(asking) : -1);
                }
            } else if (shown.isEmpty()) {
                window.showLoading(status);
            } else {
                window.showMoreLoading(status);
            }
        }

        private void cancel() {
            // callbacks of the previous run compare their generation and drop out
            generation++;
            for (int token : tokens) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
            }
            tokens.clear();
            loading = 0;
            if (aiTask != null) {
                aiTask.cancel();
                aiTask = null;
            }
            if (reader != null) {
                reader.cancel();
                reader = null;
            }
            if (voiceReader != null) {
                voiceReader.cancel();
                voiceReader = null;
            }
            if (asking != null && asking.search != null && asking.search.isBusy()) {
                asking.search.cancel();
            }
            if (search != null) {
                search.release();
                search = null;
            }
        }

        private boolean isBusy() {
            return loading > 0 || aiTask != null || reader != null && reader.isBusy() || voiceReader != null || search != null && search.isBusy();
        }

        /** A few chats at once: one after another those of a digest took minutes. */
        private void fetchSources() {
            while (loading < SOURCES_AT_ONCE && sourceIndex < sources.size()) {
                var source = sources.get(sourceIndex++);
                if (!source.done && source.loaded < source.limit && MessagesController.getInstance(account).getInputPeer(source.dialogId) != null) {
                    loading++;
                    fetchPage(source, source.offsetId);
                }
            }
            if (loading == 0) {
                readVoices(sources, this::summarize);
            }
        }

        private void finishSource() {
            loading--;
            fetchSources();
        }

        private void fetchPage(Source source, int offsetId) {
            var peer = MessagesController.getInstance(account).getInputPeer(source.dialogId);
            int limit = Math.min(PAGE_SIZE, source.limit - source.loaded);
            TLObject request;
            if (source.topicId != 0) {
                var req = new TLRPC.TL_messages_getReplies();
                req.peer = peer;
                req.msg_id = (int) source.topicId;
                req.offset_id = offsetId;
                req.offset_date = offsetId == 0 ? source.to : 0;
                req.limit = limit;
                req.min_id = source.minId;
                request = req;
            } else {
                var req = new TLRPC.TL_messages_getHistory();
                req.peer = peer;
                req.offset_id = offsetId;
                req.offset_date = offsetId == 0 ? source.to : 0;
                req.limit = limit;
                req.min_id = source.minId;
                request = req;
            }
            int currentGeneration = generation;
            int minId = source.minId;
            boolean countOwn = source.recentFallback || source.from > 0;
            // more than one request to the model holds: Telegram can ask to wait then
            boolean more = kind == KIND_CHAT && source.loaded >= SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume];
            int[] token = new int[1];
            token[0] = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> {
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
                    tokens.remove(token[0]);
                    if (error != null) {
                        if (more) {
                            // there is enough for a summary, the rest is for the button under it
                            source.hasMore = !source.recentFallback;
                            finishSource();
                        } else if (kind == KIND_CHAT) {
                            loading--;
                            fail(error.text, this::loadPortion);
                        } else {
                            // one inaccessible chat must not break the whole digest
                            failedSources++;
                            source.startPortion();
                            source.done = true;
                            source.failed = true;
                            lastError = error.text;
                            finishSource();
                        }
                        return;
                    }
                    if (page.noforwards) {
                        noforwards = true;
                        if (window != null) {
                            window.setNoforwards();
                        }
                    }
                    if (response instanceof TLRPC.messages_Messages res) {
                        // for the profiles behind the names
                        MessagesController.getInstance(account).putUsers(res.users, true);
                        MessagesController.getInstance(account).putChats(res.chats, true);
                    }
                    source.newestId = Math.max(source.newestId, page.newestId);
                    source.entries.addAll(page.entries);
                    source.voices.putAll(page.voices);
                    source.pictures.addAll(page.pictures);
                    source.loaded += page.received;
                    source.chars += page.chars;
                    source.ids.addAll(page.ids);
                    source.lowestId = Math.min(source.lowestId, page.lowestId);
                    source.oldestId = Math.min(source.oldestId, page.lowestId);
                    // the server has older unread messages; a page can be shorter than requested before the end
                    boolean hasMore = !page.ended && page.received > 0 && page.lowestId != Integer.MAX_VALUE && page.lowestId > source.minId + 1
                            && (page.received >= limit || source.loaded < source.total || source.from > 0);
                    if (hasMore && source.loaded < source.limit && source.chars < getMaxChars(source.target)) {
                        if (kind == KIND_CHAT) {
                            showProgress(LocaleController.getString(R.string.AiSummaryLoadingMessages) + " " + source.loaded);
                        }
                        fetchPage(source, page.lowestId);
                    } else if (kind == KIND_CHAT && source.entries.isEmpty() && !source.recentFallback && source.from == 0 && shown.isEmpty()) {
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
            }, more ? ConnectionsManager.RequestFlagDoNotWaitFloodWait : 0);
            tokens.add(token[0]);
        }

        /** What is said in the voice messages becomes a part of their lines. */
        private void readVoices(Collection<Source> from, Runnable next) {
            var entries = new ArrayList<SummaryPrompt.Entry>();
            var voices = new ArrayList<VoiceReader.Voice>();
            for (var source : from) {
                for (var voice : source.voices.entrySet()) {
                    entries.add(voice.getKey());
                    // what is kept on the phone does not go to a transcription service either
                    voices.add(new VoiceReader.Voice(voice.getValue(), source.target.isDevice));
                }
                source.voices.clear();
            }
            lostVoices = 0;
            if (voices.isEmpty()) {
                next.run();
                return;
            }
            int portions = 1;
            for (var source : from) {
                portions = Math.max(portions, Math.min(getMaxGroups(source.target), source.entries.size() / SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume] + 1));
            }
            voiceReader = new VoiceReader(account, voices, portions, (done, total) -> showProgress(LocaleController.formatString(R.string.AiVoicesProgress, done, total)), lost -> {
                voiceReader = null;
                lostVoices = lost;
                for (int i = 0; i < voices.size(); i++) {
                    if (!TextUtils.isEmpty(voices.get(i).text)) {
                        entries.get(i).body += " " + voices.get(i).text;
                    }
                }
                next.run();
            });
            voiceReader.start();
        }

        /** More than this is not loaded: it would not get into the prompt. */
        private int getMaxChars(AiClient.Target target) {
            int volume = SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume];
            int tokens = target.getMaxPromptTokens();
            if (kind == KIND_CHAT && target.partTokens > 0) {
                tokens = Math.min(tokens, target.partTokens);
            }
            // a token is about three letters of English and less of the other languages
            return (tokens == 0 ? volume : (int) Math.min(volume, 3L * tokens * target.maxParts)) * getMaxGroups(target);
        }

        /** Into how many groups the messages of one question may be divided: a long chat, or what a search has found in the channels. */
        private int getMaxGroups(AiClient.Target target) {
            boolean canBeMany = asking != null && asking.search != null ? isAboutChannels() : kind == KIND_CHAT || found;
            // a digest in the background has ten minutes for everything
            return canBeMany && (background == null || AiClient.canReadAtOnce(target)) ? GroupReader.getMax(target) : 1;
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
            page.received = res.messages.size();
            for (var message : res.messages) {
                if (message == null || message instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                if (message.date < source.from) {
                    page.ended = true;
                    continue;
                }
                page.lowestId = Math.min(page.lowestId, message.id);
                if (source.to > 0 && message.date >= source.to) {
                    continue;
                }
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
                if (message.noforwards && background != null && digest.isPosted()) {
                    // it may not be copied to another chat
                    continue;
                }
                var entry = createEntry(account, source.dialogId, source.topicId, messageObject, users, chats);
                if (entry == null) {
                    continue;
                }
                page.entries.add(entry);
                if (background != null && digest.isPosted() && digest.pictures && message.media instanceof TLRPC.TL_messageMediaPhoto && message.media.ttl_seconds == 0 && !message.media.spoiler && message.media.photo instanceof TLRPC.TL_photo) {
                    page.pictures.add(new Picture(message.id, message.grouped_id, message.media.photo));
                }
                if (NekoConfig.aiSummaryVoices && VoiceReader.Voice.canRead(messageObject)) {
                    page.voices.put(entry, messageObject);
                }
                page.chars += Math.min(entry.body.length(), SummaryPrompt.MAX_MESSAGE_CHARS) + entry.sender.length() + 18;
            }
        }

        private void summarize() {
            portion = new Portion();
            var self = UserConfig.getInstance(account).getCurrentUser();
            selfName = self == null ? "" : getPersonName(self);
            for (var source : sources) {
                if (source.entries.isEmpty()) {
                    continue;
                }
                recent |= source.recentFallback;
                var merged = SummaryPrompt.mergeAlbums(source.entries);
                // what the user has written is no news for them; notes in Saved Messages are there to be read again
                boolean skipOwn = NekoConfig.aiSummarySkipOwn && !found && source.dialogId != UserConfig.getInstance(account).getClientUserId();
                boolean comments = false;
                boolean onlyOwn = true;
                for (var entry : merged) {
                    onlyOwn &= entry.own;
                    comments |= !entry.context && !entry.service && !(skipOwn && entry.own);
                }
                if (skipOwn && onlyOwn && kind != KIND_CHAT) {
                    // there is nothing else to tell about this chat
                    source.entries.clear();
                    source.ids.clear();
                    continue;
                }
                for (var entry : merged) {
                    entry.aside = skipOwn && !onlyOwn && entry.own && !entry.service && !entry.context;
                }
                if (!comments) {
                    // nobody has commented: better the posts than nothing
                    for (var entry : merged) {
                        entry.context = false;
                    }
                }
                source.entries.clear();
                source.entries.addAll(merged);
                portion.groups.computeIfAbsent(source.target.setup, key -> new ArrayList<>()).add(source);
            }
            if (portion.groups.isEmpty()) {
                if (failedSources > 0 && lastError != null) {
                    if (!shown.isEmpty()) {
                        // the next try asks for the same messages of these chats again
                        for (var source : sources) {
                            if (source.failed) {
                                source.failed = false;
                                source.done = false;
                                failedSources--;
                            }
                        }
                    }
                    fail(lastError, shown.isEmpty() ? this::run : this::loadPortion);
                } else if (window == null) {
                    finishInBackground(null);
                } else if (shown.isEmpty()) {
                    window.showMessage(LocaleController.getString(getNothing()));
                } else {
                    // messages without anything to summarize, or the rest has been deleted
                    updateInfo();
                    finishPortion();
                    if (getMoreText() == null) {
                        addWarning(LocaleController.getString(R.string.AiSummaryNoOlder));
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

        /** Why there is no summary. */
        private int getNothing() {
            return !query.isEmpty() ? R.string.AiAskNotFoundChat : period != null ? R.string.AiPeriodNothing : R.string.AiSummaryNoUnread;
        }

        /** The questions to one model about the chats that it gets. */
        private ArrayList<Part> buildParts(ArrayList<Source> group) {
            if (asking != null) {
                return buildQuestionParts(group);
            }
            var target = group.get(0).target;
            var chats = new ArrayList<SummaryPrompt.Chat>();
            boolean personal = false;
            boolean posts = false;
            boolean ads = false;
            boolean aside = false;
            for (var source : group) {
                personal |= !"channel".equals(source.type);
                ads |= !"private chat".equals(source.type);
                chats.add(new SummaryPrompt.Chat(source.title, source.type, source.entries, selfName));
                for (var entry : source.entries) {
                    entry.popular = false;
                    posts |= entry.context;
                    aside |= entry.aside;
                }
            }
            String language = getLanguage();
            int maxTokens = target.getMaxPromptTokens();
            String told = getTold(target, maxTokens);
            // before the messages
            String today = getToday(getTexts(group), "", target);
            String before = today + told;
            var options = new SummaryPrompt.Options();
            options.digest = kind != KIND_CHAT;
            // a small model gets a few chats at once and mixes them up
            options.byTopics = kind == KIND_DIGEST && !target.isDevice && (digest == null ? NekoConfig.aiSummaryByTopics : digest.topics);
            options.personal = personal;
            options.posts = posts;
            options.aside = aside;
            options.continued = !told.isEmpty();
            options.period = period != null;
            options.skipAds = ads && NekoConfig.aiSummarySkipAds;
            options.posted = background != null && digest.isPosted();
            options.query = query;
            options.found = found;
            options.instructions = NekoConfig.aiSummaryInstructions;
            String system = SummaryPrompt.system(language, selfName, options);
            options.marked = kind == KIND_CHAT;
            String systemMarked = options.marked ? SummaryPrompt.system(language, selfName, options) : system;
            int room = getRoom(target, systemMarked, before);
            int partTokens = target.partTokens > 0 ? Math.min(target.partTokens, room) : room;
            var limits = new SummaryPrompt.Limits(SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume], room, partTokens,
                    target.isDevice ? DEVICE_CHATS_PER_PROMPT : options.byTopics || found ? Integer.MAX_VALUE : DIGEST_MAX_CHATS, kind == KIND_CHAT ? target.maxParts : 1, target.isDevice);
            var messages = MessageGroups.split(chats, TimeZone.getDefault(), limits, getMaxGroups(target), kind == KIND_CHAT);
            var prompts = messages.isEmpty() ? SummaryPrompt.buildAll(chats, TimeZone.getDefault(), limits) : messages;
            if (kind == KIND_CHAT && messages.isEmpty()) {
                var included = new ArrayList<SummaryPrompt.Entry>();
                for (var prompt : prompts) {
                    included.addAll(prompt.included);
                }
                if (PopularPosts.mark(included, group.get(0).type) > 0) {
                    prompts = SummaryPrompt.buildAll(chats, TimeZone.getDefault(), limits);
                }
            }
            var parts = new ArrayList<Part>();
            if (!messages.isEmpty()) {
                var systems = new ArrayList<String>();
                boolean marked = false;
                options.stage = MessageGroups.Stage.GROUP;
                // only the answer comes after what was told
                options.continued = false;
                for (var prompt : messages) {
                    options.marked = !getPopular(prompt).isEmpty();
                    marked |= options.marked;
                    systems.add(SummaryPrompt.system(language, selfName, options));
                }
                options.stage = MessageGroups.Stage.NOTES;
                options.continued = !told.isEmpty();
                options.marked = marked;
                var part = new Part(target, SummaryPrompt.system(language, selfName, options), before, "", new GroupReader(target, messages, systems, today, "", false)).with(today, false);
                part.byTopics = options.byTopics;
                parts.add(part);
                return parts;
            }
            for (var prompt : prompts) {
                if (prompt.chats > 0) {
                    var part = new Part(target, getPopular(prompt).isEmpty() ? system : systemMarked, before, "", prompt, chats).with(today, false);
                    part.byTopics = options.byTopics;
                    parts.add(part);
                }
            }
            return parts;
        }

        /** @param texts where other time zones can be named */
        private String getToday(List<TimeZones.Text> texts, String question, AiClient.Target target) {
            long now = ConnectionsManager.getInstance(account).getCurrentTime();
            var timeZone = TimeZone.getDefault();
            var all = new ArrayList<>(texts);
            all.add(0, new TimeZones.Text(question, now));
            return AiPrompts.today(now, timeZone) + TimeZones.describe(all, now, timeZone, target.isDevice, background != null && digest.isPosted());
        }

        private static ArrayList<TimeZones.Text> getTexts(List<Source> group) {
            var texts = new ArrayList<TimeZones.Text>();
            for (var source : group) {
                for (var entry : source.entries) {
                    texts.add(new TimeZones.Text(entry.body, entry.date));
                }
            }
            return texts;
        }

        /** What this model has written about the newer messages. The answer of another one can be about chats that it must not get. */
        private String getTold(AiClient.Target target, int maxTokens) {
            var told = new StringBuilder();
            for (int i = shown.size() - 1; i >= 0; i--) {
                for (var part : shown.get(i).parts) {
                    if (part.answer != null && part.model.equals(target.key)) {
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
            if (asking != null) {
                // these are told apart: the number of the posts is of all that is found
                included.removeIf(entry -> entry.alias != null);
            }
            portion.from = Integer.MAX_VALUE;
            portion.to = 0;
            for (var entry : included) {
                portion.from = Math.min(portion.from, entry.date);
                portion.to = Math.max(portion.to, entry.date);
            }
            if (asking != null) {
                asking.count = included.size();
                return;
            }
            portion.count = 0;
            int counted = 0;
            int total = 0;
            int chats = 0;
            boolean older = false;
            for (var source : sources) {
                if (!source.done) {
                    boolean left = findBoundary(source, included);
                    source.count = 0;
                    for (int id : source.ids) {
                        if (id >= source.boundary) {
                            source.count++;
                        }
                    }
                    source.older = !source.recentFallback && !found && (left || source.hasMore && !(source.limitIsCount && source.counted + source.count >= source.total));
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
                case KIND_DIGEST -> LocaleController.formatString(R.string.AiSummaryDigestInfo, getFullTitle(), chats, counted);
                case KIND_TOPICS -> LocaleController.formatString(R.string.AiSummaryTopicsInfo, getFullTitle(), chats, counted);
                default -> period != null ? LocaleController.formatString(R.string.AiSummaryMessagesInfo, getFullTitle(), counted)
                        : recent ? LocaleController.formatString(R.string.AiSummaryRecentInfo, title, counted)
                        : older && total > counted ? LocaleController.formatString(R.string.AiSummaryChatInfoOf, title, counted, total)
                        // everything is processed: the counter of the chat, some of the messages may be deleted
                        : LocaleController.formatString(R.string.AiSummaryChatInfo, title, older ? counted : total);
            };
            if (shown.isEmpty() && window != null) {
                // later it changes together with the text
                window.setSubtitle(subtitle);
            }

            note = "";
            portion.warning = "";
            portion.lost = 0;
            warning = getWarnings();
            for (var group : portion.groups.values()) {
                var target = group.get(0).target;
                if (portion.groups.size() > 1) {
                    addNote(LocaleController.formatString(target.isDevice ? R.string.AiSummaryByDeviceChats : R.string.AiSummaryByChats, target.getTitle(), group.size()));
                } else if (target.isDevice) {
                    addNote(LocaleController.formatString(R.string.AiSummaryByDevice, target.getDestination()));
                }
            }
            if (older && portion.to > 0) {
                addNote(kind == KIND_CHAT ? LocaleController.formatString(R.string.AiSummarySince, PeriodPicker.formatMoment(portion.from)) : LocaleController.getString(R.string.AiSummaryTruncated));
            }
            if (skippedChats) {
                addNote(LocaleController.formatString(period != null ? R.string.AiSummarySkippedChatsPeriod : R.string.AiSummarySkippedChats, sources.size()));
            }
            if (failedSources > 0 || missingChats > 0) {
                addWarning(LocaleController.getString(R.string.AiSummaryPartial));
            }
            if (notReady != null) {
                addWarning(LocaleController.formatString(R.string.AiSummaryPartFailed, notReady));
            }
            if (foundCut) {
                addWarning(LocaleController.getString(R.string.AiAskChannelsWait));
            }
            if (foundCount != null && !included.isEmpty()) {
                addNote(describeRead(included.size(), foundCount, portion.from, portion.to));
            }
            if (lostVoices > 0) {
                addNote(LocaleController.formatString(R.string.AiVoicesLost, lostVoices));
            }
        }

        /** Of all that is found the model gets some: the user has to know how much, and which time it is about. */
        private static String describeRead(int read, MessageSearch.Count count, int from, int to) {
            String time = PeriodPicker.describe(from, to);
            if (!count.more() && read >= count.found()) {
                return LocaleController.formatString(R.string.AiAskReadAll, read, time);
            }
            return LocaleController.formatString(count.more() ? R.string.AiAskReadMore : R.string.AiAskRead, read, Math.max(read, count.found()), time);
        }

        /** @return whether older messages of this source have not got into the prompts */
        private static boolean findBoundary(Source source, Set<SummaryPrompt.Entry> included) {
            int lowest = Integer.MAX_VALUE;
            boolean left = false;
            for (var entry : source.entries) {
                if (included.contains(entry)) {
                    lowest = Math.min(lowest, entry.getFirstId());
                }
            }
            for (var entry : source.entries) {
                // what is missing between them is told by a warning
                left |= entry.getFirstId() < lowest && lowest != Integer.MAX_VALUE;
            }
            source.boundary = left ? lowest : source.lowestId;
            return left;
        }

        private static String formatPeriod(Portion portion) {
            String from = LocaleController.formatSmallDateChat(portion.from);
            String to = LocaleController.formatSmallDateChat(portion.to);
            if (!from.equals(to)) {
                return from + " – " + to;
            }
            return from + ", " + formatClock(portion.from) + "–" + formatClock(portion.to);
        }

        private void addNote(String text) {
            if (asking != null) {
                asking.note = asking.note.isEmpty() ? text : asking.note + "\n" + text;
            } else {
                note = note.isEmpty() ? text : note + "\n" + text;
            }
        }

        private void addWarning(String text) {
            if (asking != null) {
                addNote(text);
            } else {
                // an error of a server can have several lines
                text = text.trim().replaceAll("\\s*[\\r\\n]+\\s*", " ");
                portion.warning = addLine(portion.warning, text);
                warning = addLine(warning, text);
            }
        }

        /** A line that differs only in a number is told once, as it was the last time: "try again in 43 s". */
        private static String addLine(String lines, String line) {
            if (line.isEmpty()) {
                return lines;
            }
            var result = new StringBuilder();
            for (var other : lines.split("\n")) {
                if (!other.isEmpty() && !other.replaceAll("\\d+", "0").equals(line.replaceAll("\\d+", "0"))) {
                    result.append(other).append('\n');
                }
            }
            return result.append(line).toString();
        }

        private static String describeUnread(List<int[]> unread, String error) {
            var times = new ArrayList<String>();
            for (var time : unread) {
                times.add(PeriodPicker.describe(time[0], time[1]));
            }
            return LocaleController.formatString(R.string.AiGroupsNotRead, TextUtils.join(", ", times), error);
        }

        /** What is missing in the portions that are shown. */
        private String getWarnings() {
            String warnings = "";
            var unread = new ArrayList<int[]>();
            String unreadError = "";
            int lost = 0;
            String lostBy = "";
            for (int i = 0; i < shown.size(); i++) {
                var portion = shown.get(i);
                for (var line : portion.warning.split("\n")) {
                    warnings = addLine(warnings, line);
                }
                for (var time : portion.unread) {
                    // the next portion has begun with what is older than the read messages
                    if (i + 1 == shown.size() || time[1] > portion.from) {
                        unread.add(time);
                        unreadError = portion.unreadError;
                    }
                }
                if (portion.lost > 0) {
                    lost += portion.lost;
                    lostBy = portion.lostBy;
                }
            }
            if (!unread.isEmpty()) {
                Collections.sort(unread, (a, b) -> Integer.compare(a[0], b[0]));
                warnings = addLine(warnings, describeUnread(unread, unreadError));
            }
            return lost == 0 ? warnings : addLine(warnings, LocaleController.formatString(R.string.AiSummaryBlocked, lostBy, lost));
        }

        private void requestSummary() {
            cancel();
            if (asking == null && renewTargets()) {
                // the prompts are made for the models
                if (shown.isEmpty()) {
                    run();
                } else {
                    loadPortion();
                }
                return;
            }
            portion.partError = null;
            portion.planLimit = false;
            portion.blockedError = null;
            portion.refused.clear();
            for (var part : new ArrayList<>(portion.parts)) {
                if (part.reader != null && part.answer == null) {
                    if (part.reader.isWhole() || getMaxGroups(part.target) > 1) {
                        part.reader.again();
                    } else {
                        // the user has switched the groups off
                        rebuild(part.target.setup);
                    }
                }
            }
            requestPart(0);
        }

        private void requestPart(int index) {
            var parts = portion.parts;
            // answers from the last minutes
            while (index < parts.size() && (parts.get(index).answer != null || fromCache(parts.get(index)) || portion.refused.contains(parts.get(index).target.key))) {
                index++;
            }
            if (index >= parts.size()) {
                showSummary();
                return;
            }
            var part = parts.get(index);
            String status = LocaleController.formatString(asking != null ? R.string.AiAskSearching : R.string.AiSummarySummarizing, portion.count);
            if (parts.size() > 1) {
                status += "\n" + LocaleController.formatString(R.string.AiSummaryPart, index + 1, parts.size());
            }
            if (part.target.isDevice) {
                status += "\n" + LocaleController.formatString(R.string.AiSummaryDeviceWait, part.target.getDestination());
            }
            int current = index;
            if (part.reader != null) {
                readGroups(current, status);
                return;
            }
            showProgress(status);
            int currentGeneration = generation;
            aiTask = AiClient.complete(part.target, part.system, part.user, part.getStable(), (answer, error) -> {
                if (currentGeneration == generation) {
                    aiTask = null;
                    addAnswer(current, answer, error, error == null ? 0 : SummaryPrompt.estimateTokens(part.system) + SummaryPrompt.estimateTokens(part.user));
                }
            });
        }

        /** Many messages: groups of them are read at the same time, and the answer is made from the notes. */
        private void readGroups(int index, String status) {
            var part = portion.parts.get(index);
            reader = part.reader;
            Runnable onProgress = () -> showProgress(status + "\n" + part.reader.getStatus());
            reader.read(new GroupReader.Listener() {
                @Override
                public void onProgress() {
                    onProgress.run();
                }

                @Override
                public void onRead() {
                    part.putNotes();
                    updateInfo();
                    if ((asking != null || !query.isEmpty()) && reader.isNothing()) {
                        reader = null;
                        setNoAnswer(part);
                        requestPart(index + 1);
                        return;
                    }
                    reader.finish(part.system, part.user, onProgress, (answer, error1) -> {
                        reader = null;
                        addAnswer(index, answer, error1, error1 == null ? 0 : SummaryPrompt.estimateTokens(part.system) + SummaryPrompt.estimateTokens(part.user));
                    });
                }

                @Override
                public void onFailed(Throwable error, int estimate) {
                    reader = null;
                    addAnswer(index, null, error, estimate);
                }
            });
        }

        /** Where a phone number of the answer can come from. */
        private List<String> getKnownTexts(Part part) {
            var texts = new ArrayList<String>();
            texts.add(asking.text);
            for (var entry : part.prompt.included) {
                texts.add(entry.body);
            }
            for (var sources : asking.groups.values()) {
                for (var source : sources) {
                    // "Таксі 050..." is the title of a channel too
                    texts.add(source.title);
                }
            }
            for (var asked : getAsked(part.target)) {
                texts.add(asked.answer());
            }
            return texts;
        }

        /** Nothing has been found, or nobody knows what is in the rest: then only the rest is read by another try. */
        private void setNoAnswer(Part part) {
            if (part.reader == null || part.reader.isWhole()) {
                part.answer = AiPrompts.NO_ANSWER;
            } else {
                portion.partError = getMessage(part.reader.getError());
            }
        }

        private static String getMessage(Throwable error) {
            String message = error == null ? null : error.getLocalizedMessage();
            return TextUtils.isEmpty(message) ? LocaleController.getString(R.string.ErrorOccurred) : message;
        }

        /**
         * Keeps the answer to one of the questions, and goes on with the next one.
         *
         * @param estimate of the tokens of a request that has failed
         */
        private void addAnswer(int index, AiProtocol.Answer answer, Throwable error, int estimate) {
            var part = portion.parts.get(index);
            portion.planLimit |= error instanceof ChatGptClient.LimitException;
            if (error instanceof AiCoreClient.RefusedException || error instanceof ChatGptClient.LimitException) {
                portion.refused.add(part.target.key);
            }
            if (error instanceof AiProtocol.TooLongException tooLong && !part.target.isDevice
                    && portion.shortened.merge(part.target.key, 1, Integer::sum) <= MAX_SHORTENED) {
                part.target.learn(tooLong, estimate);
                limited = part.target;
                rebuild(part.target.setup);
                // from the beginning: the finished ones keep their answers
                requestPart(0);
                return;
            }
            if (error instanceof AiCoreClient.BlockedException && replaceBlocked(index)) {
                requestPart(index);
                return;
            }
            if (error != null || answer == null) {
                // the other models can still answer
                if (error instanceof AiCoreClient.BlockedException) {
                    portion.blockedError = getMessage(error);
                } else {
                    portion.partError = getMessage(error);
                }
            } else if (part.reader != null && (asking != null || !query.isEmpty()) && AiPrompts.isNoAnswer(answer.getText())) {
                setNoAnswer(part);
            } else {
                String text = AiPrompts.withoutMarkdown(answer.getText());
                if (part.reader != null) {
                    text = part.reader.check(text);
                }
                part.answer = SummaryPrompt.nameUser(part.target.isDevice ? SummaryPrompt.nameSigns(text, part.prompt.included) : text, selfName);
                if (asking != null && asking.search != null && isAboutChannels()) {
                    part.answer = PhoneNumbers.hideUnknown(part.answer, getKnownTexts(part), LocaleController.getString(R.string.AiFindGroupsNoPhone));
                }
                part.cut = answer.getCut() || part.reader != null && part.reader.isCut();
                if (!part.cut && (part.reader == null || part.reader.isWhole())) {
                    // a cut answer is not cached: asking again can give the whole one
                    cache.put(getCacheKey(part), new CachedAnswer(part.answer, SystemClock.elapsedRealtime()));
                }
            }
            requestPart(index + 1);
        }

        /**
         * The content filter of AICore stops a whole question because of a few messages, and news about a war at all.
         * The downloaded model has no such filter and gets the question instead, also on the phone. Without it the
         * question is asked in halves, so that only the messages around the stopped ones are lost.
         */
        private boolean replaceBlocked(int index) {
            var part = portion.parts.get(index);
            var other = AiClient.getUnfilteredDeviceTarget(portion.parts.get(index).target.chats);
            if (other != null) {
                portion.parts.remove(index);
                portion.parts.addAll(index, part.to(other));
                return true;
            }
            var halves = portion.halved < MAX_HALVED ? part.halve() : new ArrayList<Part>();
            if (halves.isEmpty()) {
                part.blockedBy = part.target;
                return false;
            }
            portion.halved++;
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
            if (!lost.isEmpty() && asking != null) {
                addNote(LocaleController.formatString(R.string.AiSummaryBlocked, by.getDestination(), lost.size()));
            } else if (!lost.isEmpty()) {
                portion.lost = lost.size();
                portion.lostBy = by.getDestination();
            }
        }

        /** The questions to a model again, with the limit that it has told. */
        private void rebuild(String setup) {
            int position = 0;
            while (!portion.parts.get(position).target.setup.equals(setup)) {
                position++;
            }
            for (int i = portion.parts.size() - 1; i >= position; i--) {
                if (portion.parts.get(i).target.setup.equals(setup)) {
                    portion.parts.remove(i);
                }
            }
            portion.parts.addAll(position, buildParts(portion.groups.get(setup)));
            updateInfo();
        }

        private String getCacheKey(Part part) {
            return account + "|" + part.target.setup + "|" + Utilities.SHA256(part.getQuestion());
        }

        private boolean fromCache(Part part) {
            var cached = cache.get(getCacheKey(part));
            if (cached == null || cached.time < notBefore || asking != null && asking.previous != null || SystemClock.elapsedRealtime() - cached.time >= RESULT_CACHE_MS) {
                return false;
            }
            part.answer = cached.text;
            // only whole answers are kept, nothing is left to read
            part.reader = null;
            return true;
        }

        private void showSummary() {
            if (!portion.isAnswered()) {
                fail(portion.getError(), this::requestSummary);
                return;
            }
            if (asking == null && !query.isEmpty() && !hasAnything()) {
                if (portion.getError() != null) {
                    // nobody knows what is in the rest
                    fail(portion.getError(), this::requestSummary);
                } else {
                    showNothing();
                }
                return;
            }
            if (portion.isCut()) {
                addWarning(LocaleController.getString(R.string.AiSummaryCut));
            }
            addBlockedNotes();
            if (portion.partError != null) {
                addWarning(LocaleController.formatString(kind == KIND_CHAT ? R.string.AiSummaryPartFailedChat : R.string.AiSummaryPartFailed, portion.partError));
            }
            portion.unread.clear();
            for (var part : portion.parts) {
                if (part.reader != null && part.answer != null && !part.reader.isWhole()) {
                    portion.unread.addAll(part.reader.getMissing());
                    portion.unreadError = getMessage(part.reader.getError());
                }
            }
            if (!portion.unread.isEmpty() && (asking != null || kind != KIND_CHAT)) {
                addWarning(describeUnread(portion.unread, portion.unreadError));
            }
            if (asking != null) {
                showAnswer();
                return;
            }
            finishPortion();
            shown.add(portion);
            warning = getWarnings();
            for (var part : portion.parts) {
                part.release();
                for (var entry : part.prompt.included) {
                    // the messages themselves are kept for questions, as much of them as a prompt holds
                    if (entry.body.length() > SummaryPrompt.LONG_MESSAGE_CHARS) {
                        entry.body = entry.body.substring(0, SummaryPrompt.LONG_MESSAGE_CHARS) + "…";
                    }
                }
            }
            finishedAt = SystemClock.elapsedRealtime();
            madeAt = ConnectionsManager.getInstance(account).getCurrentTime();
            kept.put(getKey(account, key), this);
            if (digest != null && !once && (digest.on || digest.isPosted())) {
                // the app can be stopped before the user opens it again
                shownNote = note;
                shownWarning = warning;
                shownSubtitle = subtitle;
                saveDigest(this);
            }
            present(null, null, shown.size() - 1);
        }

        /** Whether an answer tells about the only thing that the digest is about. */
        private boolean hasAnything() {
            boolean anything = false;
            for (var part : portion.parts) {
                if (part.answer != null) {
                    part.answer = AiPrompts.withoutNoAnswer(part.answer).trim();
                    anything |= !part.answer.isEmpty();
                }
            }
            return anything;
        }

        /** There is nothing about it in these messages. */
        private void showNothing() {
            finishPortion();
            boolean older = false;
            for (var source : sources) {
                older |= !source.done;
            }
            if (older && shown.isEmpty() && ++emptyPortions < MAX_EMPTY_PORTIONS) {
                // it can be in the messages before them
                loadPortion();
            } else if (window == null) {
                finishInBackground(null);
            } else if (shown.isEmpty()) {
                window.showMessage(LocaleController.getString(getNothing()));
            } else {
                addWarning(LocaleController.getString(older ? R.string.AiSummaryNothingAbout : R.string.AiSummaryNoOlder));
                present(null, null, -1);
            }
        }

        /** The next portion starts below this one. */
        private void finishPortion() {
            if (window != null) {
                window.setSubtitle(subtitle);
            }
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
         * @param scrollTo the portion to show, or the question, see {@link #getPosition}; -1 to stay
         */
        private void present(String error, Runnable retry, int scrollTo) {
            presentedError = error;
            presentedRetry = retry;
            if (error == null) {
                shownNote = note;
                shownWarning = warning;
                shownSubtitle = subtitle;
            }
            if (window == null) {
                finishInBackground(error);
                return;
            }
            window.setResult();
            if (fragment == null) {
                unseen = scrollTo >= 0 ? scrollTo : unseen;
                return;
            }
            render(scrollTo);
        }

        @Override
        public boolean render() {
            int scrollTo = unseen;
            unseen = -1;
            render(scrollTo);
            return scrollTo >= 0;
        }

        /** What the window shows since the last {@link #present}: an unfinished portion has changed the notes and the warnings already. */
        private void render(int scrollTo) {
            String error = presentedError;
            var view = window.getView();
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
            var about = new StringBuilder(shownNote);
            if (madeAt > 0) {
                about.append(about.length() == 0 ? "" : "\n").append(LocaleController.formatString(R.string.AiSummaryMade, PeriodPicker.formatMoment(madeAt)));
            }
            SummaryBottomSheet.appendAbout(text, about, fragment.getResourceProvider());
            for (var question : questions) {
                text.append(text.length() == 0 ? "" : "\n\n");
                if (scrollTo > 0 && scrollTo == getPosition(question)) {
                    offset = text.length();
                }
                appendQuestion(text, question);
            }
            var notes = new SpannableStringBuilder(error == null ? shownWarning : addLine(getWarnings(), LocaleController.formatString(R.string.AiSummaryMoreFailed, error)));
            var limits = new ArrayList<>(shown);
            if (error != null) {
                // one that was given up does not matter any more
                limits.add(asking == null ? portion : suspended);
            }
            if (notes.length() > 0 && limits.stream().anyMatch(portion -> portion != null && portion.planLimit)) {
                SummaryBottomSheet.appendPlanUsage(notes);
            }
            if (limitSaved) {
                limitSaved = false;
                notes.append(notes.length() == 0 ? "" : "\n").append(LocaleController.getString(R.string.AiSummaryTooLongSaved));
            }
            if (error == null && limited != null && limited.getCanSaveLimit()) {
                appendLimitHint(notes, limited);
            }
            boolean examples = kind == KIND_QUESTIONS && questions.isEmpty();
            if (examples) {
                appendExamples(text);
            }
            view.setOnContinue(getChat() == null ? null : this::continueReading);
            view.setNewer(getNewer());
            String more = error != null ? LocaleController.getString(R.string.Retry) : getMoreText();
            view.setCopyable(!examples);
            view.showResult(text, notes, more, error != null ? presentedRetry : this::loadPortion, scrollTo > 0 ? offset : scrollTo);
        }

        /** The screen of the chat that the summary is about, null if the window is on another one. */
        private ChatActivity getChat() {
            return (kind == KIND_CHAT || kind == KIND_TOPICS) && isChat(fragment, sources.get(0).dialogId, kind == KIND_TOPICS ? 0 : sources.get(0).topicId) ? (ChatActivity) fragment : null;
        }

        /** The questions come after the portions. */
        private int getPosition(Question question) {
            return shown.size() + questions.indexOf(question);
        }

        private void ask(String text) {
            if (asking != null || window == null || shown.isEmpty() && kind != KIND_QUESTIONS) {
                return;
            }
            var question = new Question(text);
            questions.add(question);
            ask(question);
        }

        /** Asks the models about the messages that they have summarized. */
        private void ask(Question question) {
            if (asking != null || isBusy()) {
                return;
            }
            boolean repeat = !renewTargets() && question.canRepeat() && canReadGroups(question);
            if (!startQuestion(question)) {
                return;
            }
            if (repeat) {
                requestSummary();
                return;
            }
            question.clear();
            if (question.web != null) {
                askWeb(question);
                return;
            }
            if (kind == KIND_QUESTIONS || question.search != null) {
                search(question);
                return;
            }
            var copies = new LinkedHashMap<String, Source>();
            for (var portion : shown) {
                for (var part : portion.parts) {
                    for (var entry : part.prompt.included) {
                        copies.computeIfAbsent(Digest.getKey(entry.dialogId, entry.topicId), key -> getCopy(entry)).entries.add(entry.copy());
                    }
                }
            }
            askAbout(copies.values());
        }

        /** Whether the settings still let the same model read the groups that the messages are from. */
        private boolean canReadGroups(Question question) {
            var allowed = NekoConfig.getAiSearchGroups(UserConfig.getInstance(account).getClientUserId());
            var controller = MessagesController.getInstance(account);
            for (var sources : question.groups.values()) {
                for (var source : sources) {
                    if (isAboutChannels() && !"channel".equals(source.type) && (!NekoConfig.aiSearchGroups || !AiClient.getTarget(NekoConfig.AI_CHATS_GROUPS).isSame(source.target)
                            || !GroupSearch.canRead(account, allowed, source.dialogId, controller.getChat(-source.dialogId)))) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** Nothing of the chats goes there: the user has seen the text. */
        private void askWeb(Question question) {
            showProgress(LocaleController.getString(R.string.AiAskWebSearching));
            String input = AiPrompts.today(ConnectionsManager.getInstance(account).getCurrentTime(), TimeZone.getDefault()) + AiPrompts.town(question.webTown) + AiPrompts.questionTail(question.text);
            aiTask = AiClient.complete(question.web, AiPrompts.withInstructions(AiPrompts.web(getLanguage()), NekoConfig.aiSummaryInstructions, false, true), input, Collections.emptyList(), true, 0, (answer, error) -> {
                aiTask = null;
                if (answer == null) {
                    question.planLimit = error instanceof ChatGptClient.LimitException;
                    fail(error == null ? null : error.getLocalizedMessage(), null);
                    return;
                }
                question.webAnswer = AiPrompts.withoutMarkdown(answer.getText()).trim();
                question.webSources = WebQuestion.limit(answer.sources);
                // without the search it is from the memory of the model
                question.note = answer.noSearch == null ? LocaleController.formatString(R.string.AiAskWebBy, question.web.getTitle()) : "";
                for (var note : new String[]{WebQuestion.describeQueries(answer), WebQuestion.describeRefusal(answer, question.web)}) {
                    question.note += note == null ? "" : question.note.isEmpty() ? note : "\n" + note;
                }
                endQuestion();
                keepQuestions();
                present(presentedError, presentedRetry, getPosition(question));
            });
        }

        /**
         * Shows the text that goes to the web, and who gets it.
         *
         * @param old the question to the web that this one comes instead of, null for a new one
         */
        private void editWeb(Question old, String text) {
            var target = AiClient.getWebTarget();
            if (target == null || window == null || window.getView() == null || !canAsk()) {
                return;
            }
            WebQuestion.edit(window.getView(), target, text, old == null || !old.webTown.isEmpty(), (asked, town) -> {
                if (!canAsk()) {
                    return;
                }
                var question = new Question(asked);
                question.web = target;
                question.webTown = town;
                int index = old == null ? -1 : questions.indexOf(old);
                if (index >= 0) {
                    question.previous = old.error == null ? old : null;
                    questions.set(index, question);
                } else {
                    questions.add(question);
                }
                ask(question);
            });
        }

        private boolean canAsk() {
            return asking == null && window != null && fragment != null && !isBusy();
        }

        /** Once more: there can be new messages, or the first answer was not good. */
        private void repeat(Question question) {
            replace(question, question.copy());
        }

        /** @param chosen null for all the time */
        private void repeat(Question question, Period chosen) {
            var again = question.copy();
            again.timed = true;
            again.period = chosen;
            replace(question, again);
        }

        private void replace(Question question, Question again) {
            int index = questions.indexOf(question);
            if (index >= 0 && canAsk()) {
                questions.set(index, again);
                ask(again);
            }
        }

        /** The new answer has not come: the one that was there is shown again. */
        private Question restore(Question question) {
            var previous = question.previous;
            if (previous == null) {
                return question;
            }
            questions.set(questions.indexOf(question), previous);
            // the user knows about the own stop
            previous.failure = question.error.equals(LocaleController.getString(R.string.AiAskStopped)) ? "" : question.error;
            previous.planLimit = question.planLimit;
            return previous;
        }

        private QuestionActions getActions(Question question) {
            if (question.web != null) {
                return new QuestionActions(this::canAsk, () -> editWeb(question, question.text), null, null, null, null, () -> remove(question));
            }
            // what the chats do not tell is no question to the web, and what the channels do not can be there
            Runnable web = isAboutChannels() && AiClient.getWebTarget() != null ? () -> editWeb(null, question.text) : null;
            // a question about a summary is about its messages, whatever their time is
            boolean searched = kind == KIND_QUESTIONS || question.search != null;
            return new QuestionActions(this::canAsk, () -> repeat(question), !searched ? null : () -> {
                if (canAsk()) {
                    QuestionActions.pickTime(fragment, window.getView(), question.period, chosen -> repeat(question, chosen));
                }
            }, null, web, () -> {
                if (window != null && window.getView() != null) {
                    window.getView().suggest(question.text);
                }
            }, () -> remove(question));
        }

        /** The next questions do not get it either. */
        private void remove(Question question) {
            int index = questions.indexOf(question);
            if (index < 0 || !canAsk()) {
                return;
            }
            questions.remove(index);
            showRest(R.string.AiAskRemoved, () -> questions.add(Math.min(index, questions.size()), question));
        }

        /** Not while older messages are being summarized. */
        private boolean canClear() {
            return !questions.isEmpty() && fragment != null && (asking != null || !isBusy());
        }

        /** The summary stays. */
        private void clearQuestions() {
            if (!canClear()) {
                return;
            }
            if (asking != null) {
                cancel();
                var question = asking;
                question.error = LocaleController.getString(R.string.AiAskStopped);
                endQuestion();
                restore(question);
            }
            var cleared = new ArrayList<>(questions);
            questions.clear();
            showRest(R.string.AiAskCleared, () -> questions.addAll(0, cleared));
        }

        /** After some of the questions are gone. @param undo puts them back */
        private void showRest(int text, Runnable undo) {
            keepQuestions();
            present(presentedError, presentedRetry, -1);
            window.getView().showUndo(text, () -> {
                undo.run();
                keepQuestions();
                if (window != null && (asking != null || !isBusy())) {
                    present(presentedError, presentedRetry, -1);
                }
            });
        }

        /** A window that has only questions is kept while there are some. */
        private void keepQuestions() {
            if (kind != KIND_QUESTIONS) {
                return;
            }
            if (questions.isEmpty()) {
                kept.remove(getKey(account, key));
                finishedAt = 0;
            } else {
                keep();
            }
        }

        /** The first words of a question, for the ones who do not know what can be asked. */
        private void appendExamples(SpannableStringBuilder text) {
            boolean channels = isAboutChannels();
            var view = window.getView();
            appendGray(text, period != null ? LocaleController.formatString(R.string.AiAskPeriodInfo, PeriodPicker.describe(period)) : LocaleController.getString(channels ? R.string.AiFindPostsInfo : sources.get(0).topicId != 0 ? R.string.AiAskTopicInfo : R.string.AiAskChatInfo));
            if (channels && NekoConfig.aiSearchGroups) {
                text.append("\n\n");
                appendGray(text, LocaleController.getString(R.string.AiFindGroupsInfo));
            }
            for (int example : channels ? new int[]{R.string.AiAskChatNews, R.string.AiFindPostsWhen, R.string.AiFindPostsSaid}
                    : new int[]{R.string.AiAskChatNews, R.string.AiAskChatSaid, R.string.AiAskChatDecided, R.string.AiAskChatWho}) {
                text.append("\n\n");
                String words = LocaleController.getString(example);
                int start = text.length();
                text.append(words).append("…");
                text.setSpan(new SummaryBottomSheet.ActionSpan(true, () -> view.suggest(words + " ")), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        /** An empty one for the messages that are found. */
        private Source getSearched(Question question) {
            var source = sources.get(0);
            var controller = MessagesController.getInstance(account);
            // the summary of a forum that is shown as one chat is made of its topics
            boolean whole = question.everywhere || sources.size() > 1;
            return new Source(source.target, source.dialogId, whole ? 0 : source.topicId, whole ? getDialogTitle(controller, source.dialogId) : source.title, whole ? getDialogType(controller, source.dialogId) : source.type, 0, 1, 0, false);
        }

        /** The answer can be anywhere in the chat. */
        private void search(Question question) {
            var source = getSearched(question);
            question.askedOf.add(source.target.key);
            question.read = 0;
            question.groupsRead = 0;
            question.groupTitles.clear();
            String earlier = AiPrompts.earlier(getAsked(source.target), AiPrompts.MAX_EARLIER_CHARS / 5);
            var listener = new MessageSearch.Listener() {
                @Override
                public void onProgress(String status) {
                    showProgress(status);
                }

                @Override
                public void onFound(TLRPC.messages_Messages found, Map<Integer, Integer> ranks) {
                    question.ranks = ranks;
                    if (found.messages.isEmpty()) {
                        showAnswer();
                    } else {
                        read(question, found);
                    }
                }

                @Override
                public void onFailed(Throwable error, String message) {
                    question.planLimit = error instanceof ChatGptClient.LimitException;
                    fail(message, null);
                }
            };
            // a question about a summary looks everywhere if the answer is not there
            if (!question.timed && question.previous == null) {
                question.period = kind == KIND_QUESTIONS ? period : null;
            }
            question.from = question.period == null ? 0 : question.period.getStart(ConnectionsManager.getInstance(account).getCurrentTime());
            int to = question.period == null ? 0 : question.period.to();
            question.search = isAboutChannels() ? new PostSearch(account, source.target, question.text, earlier, question.from, to, listener)
                    : new ChatSearch(account, source.target, source.dialogId, source.topicId, source.title, source.type, selfName, question.text, earlier, question.from, to, listener);
            if (question.timed) {
                question.search.ignoreTime();
            }
            if (question.search instanceof PostSearch posts && NekoConfig.aiSearchGroups) {
                var groups = AiClient.getTarget(NekoConfig.AI_CHATS_GROUPS);
                if (groups.isReady()) {
                    posts.withGroups(groups);
                }
            }
            if (kind == KIND_QUESTIONS) {
                // the window can be closed before the answer
                keep();
            }
            question.search.find();
        }

        private void keep() {
            finishedAt = SystemClock.elapsedRealtime();
            kept.put(getKey(account, key), this);
        }

        /** The posts of the channels become lines for a model: every channel is a chat of its own, and so is every group. */
        private void readPosts(AiClient.Target target, TLRPC.messages_Messages found, Consumer<ArrayList<Source>> next) {
            var controller = MessagesController.getInstance(account);
            var channels = new LinkedHashMap<Long, Source>();
            var results = new HashMap<Long, TLRPC.messages_Messages>();
            // the app may not know a group yet that has been silent for long
            controller.putUsers(found.users, false);
            controller.putChats(found.chats, false);
            for (var message : found.messages) {
                long dialogId = MessageObject.getDialogId(message);
                channels.computeIfAbsent(dialogId, id -> {
                    String type = getDialogType(controller, id);
                    return new Source("channel".equals(type) ? target : AiClient.getTarget(NekoConfig.AI_CHATS_GROUPS), id, 0, getDialogTitle(controller, id), type, 0, 1, 0, false);
                });
                results.computeIfAbsent(dialogId, id -> {
                    var result = new TLRPC.TL_messages_messages();
                    result.users = found.users;
                    result.chats = found.chats;
                    return result;
                }).messages.add(message);
            }
            int currentGeneration = generation;
            Utilities.globalQueue.postRunnable(() -> {
                var pages = new HashMap<Long, Page>();
                // one person can write in several groups
                var members = new HashMap<Long, String>();
                for (var source : channels.values()) {
                    var page = new Page();
                    try {
                        parsePage(source, 0, true, results.get(source.dialogId), page);
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                    Collections.sort(page.entries, (a, b) -> Integer.compare(a.id, b.id));
                    if (!"channel".equals(source.type)) {
                        hideNames(page.entries, results.get(source.dialogId).messages, members);
                    }
                    pages.put(source.dialogId, page);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (currentGeneration != generation) {
                        return;
                    }
                    var read = new ArrayList<Source>();
                    for (var source : channels.values()) {
                        var page = pages.get(source.dialogId);
                        if (page.noforwards || controller.isPeerNoForwards(source.dialogId)) {
                            noforwards = true;
                            if (window != null) {
                                window.setNoforwards();
                            }
                        }
                        source.entries.addAll(page.entries);
                        source.pictures.addAll(page.pictures);
                        source.ids.addAll(page.ids);
                        source.lowestId = page.lowestId;
                        source.newestId = page.newestId;
                        if (!source.entries.isEmpty()) {
                            read.add(source);
                        }
                    }
                    next.accept(read);
                });
            });
        }

        /** Those who write in a group have not agreed to be read by a model: it only has to know who is the same person. */
        private static void hideNames(List<SummaryPrompt.Entry> entries, List<TLRPC.Message> messages, Map<Long, String> members) {
            var posts = new HashSet<Integer>();
            for (var message : messages) {
                if (isPostOfChannel(message)) {
                    posts.add(message.id);
                }
            }
            entries.removeIf(entry -> entry.service);
            for (var entry : entries) {
                boolean isPost = posts.contains(entry.id);
                entry.alias = isPost ? AiPrompts.CHANNEL : members.computeIfAbsent(entry.senderId, id -> AiPrompts.MEMBER + (members.size() + 1));
                // it has been found as the others have, and is read as a whole
                entry.context = false;
            }
        }

        /** As in {@link MessageObject#isForwardedChannelPost}: a channel writes in its group by itself. */
        private static boolean isPostOfChannel(TLRPC.Message message) {
            return message.fwd_from != null && message.fwd_from.channel_post != 0 && message.from_id instanceof TLRPC.TL_peerChannel && message.fwd_from.saved_from_peer instanceof TLRPC.TL_peerChannel
                    && message.from_id.channel_id == message.fwd_from.saved_from_peer.channel_id;
        }

        /** A model sees only one of the same posts, so it is told how many there are. */
        private static void addCopies(Question question, List<Source> read) {
            var copies = new HashMap<String, Integer>();
            for (var post : question.getPosts()) {
                copies.put(post.dialogId + "|" + post.id, post.others.size());
            }
            for (var source : read) {
                for (var entry : source.entries) {
                    entry.copies = entry.alias != null ? 0 : copies.getOrDefault(entry.dialogId + "|" + entry.id, 0);
                }
            }
        }

        /** The messages become lines for a model. */
        private void read(Question question, TLRPC.messages_Messages found) {
            if (isAboutChannels()) {
                readPosts(sources.get(0).target, found, read -> {
                    addCopies(question, read);
                    if (read.isEmpty()) {
                        showAnswer();
                    } else {
                        askAbout(read);
                    }
                });
                return;
            }
            var copy = getSearched(question);
            boolean forum = copy.topicId == 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-copy.dialogId));
            int currentGeneration = generation;
            Utilities.globalQueue.postRunnable(() -> {
                var page = new Page();
                try {
                    parsePage(copy, 0, true, found, page);
                } catch (Exception e) {
                    FileLog.e(e);
                }
                if (forum) {
                    var topics = new HashMap<Integer, Long>();
                    for (var message : found.messages) {
                        topics.put(message.id, MessageObject.getTopicId(account, message, true));
                    }
                    for (var entry : page.entries) {
                        entry.topicId = topics.get(entry.id);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (currentGeneration != generation || asking != question) {
                        return;
                    }
                    if (page.noforwards) {
                        noforwards = true;
                        window.setNoforwards();
                    }
                    copy.voices.putAll(page.voices);
                    copy.entries.addAll(page.entries);
                    readVoices(Collections.singletonList(copy), () -> {
                        var merged = SummaryPrompt.mergeAlbums(copy.entries);
                        copy.entries.clear();
                        copy.entries.addAll(merged);
                        if (merged.isEmpty()) {
                            showAnswer();
                        } else {
                            askAbout(Collections.singletonList(copy));
                        }
                    });
                });
            });
        }

        private boolean startQuestion(Question question) {
            if (asking != null || window == null || isBusy()) {
                // older messages are being summarized
                return false;
            }
            question.error = null;
            question.note = "";
            question.failure = "";
            ExchangeRates.refresh();
            suspended = portion;
            asking = question;
            portion = question;
            window.setAsking(true);
            return true;
        }

        /** The question is answered, or not. */
        private void endQuestion() {
            asking.status = null;
            if (asking.error == null) {
                asking.release();
                asking.previous = null;
            }
            portion = suspended;
            suspended = null;
            asking = null;
            if (window != null) {
                window.setAsking(false);
            }
        }

        /** The chat of a message, without its messages. */
        private Source getCopy(SummaryPrompt.Entry entry) {
            for (var source : sources) {
                if (source.dialogId == entry.dialogId && source.topicId == entry.topicId) {
                    return new Source(source.target, source.dialogId, source.topicId, source.title, source.type, 0, SummaryPrompt.VOLUME_MESSAGES[NekoConfig.aiSummaryVolume], 0, false);
                }
            }
            throw new IllegalStateException();
        }

        private void askAbout(Collection<Source> copies) {
            for (var source : copies) {
                asking.askedOf.add(source.target.key);
                asking.groups.computeIfAbsent(source.target.setup, key -> new ArrayList<>()).add(source);
            }
            for (var group : asking.groups.values()) {
                asking.parts.addAll(buildParts(group));
            }
            updateInfo();
            requestSummary();
        }

        private ArrayList<Part> buildQuestionParts(ArrayList<Source> group) {
            var target = group.get(0).target;
            var chats = new ArrayList<SummaryPrompt.Chat>();
            boolean personal = false;
            for (var source : group) {
                personal |= !"channel".equals(source.type);
            }
            boolean several = sources.size() > 1 || isAboutChannels();
            var searched = asking.search == null ? AiPrompts.Searched.NONE : isAboutChannels() ? AiPrompts.Searched.POSTS : AiPrompts.Searched.CHAT;
            String system = AiPrompts.withInstructions(AiPrompts.question(getLanguage(), selfName, several, personal, searched), NekoConfig.aiSummaryInstructions, target.isDevice, false);
            String earlier = AiPrompts.earlier(getAsked(target), target.isDevice ? AiPrompts.MAX_EARLIER_CHARS / 5 : AiPrompts.MAX_EARLIER_CHARS);
            // a service reads the same beginning again for less, and a small model loses the messages out of sight
            String before = target.isDevice ? earlier : "";
            // what a search has found is another thing for every question
            boolean again = !target.isDevice && asking.search == null;
            String limited = asking.search == null ? "" : AiPrompts.limited(asking.search.getTime(), asking.timed, personal && isAboutChannels(), TimeZone.getDefault());
            var texts = getTexts(group);
            String today = getToday(texts, asking.text, target);
            String town = searched == AiPrompts.Searched.POSTS ? AiPrompts.town(NekoConfig.aiTown) : "";
            String after = "\n" + (target.isDevice ? "" : earlier) + today + ExchangeRates.describe(asking.text, TimeZones.Text.plain(texts)) + limited + town + AiPrompts.questionTail(asking.text);
            if (target.isDevice) {
                before = SummaryPrompt.basicPlane(before);
                after = SummaryPrompt.basicPlane(after);
            }
            // as much as the summary was made of
            int portions = asking.search != null ? 1 : shown.size();
            var limits = new SummaryPrompt.Limits(SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume] * portions, getRoom(target, system, before + after),
                    target.isDevice ? DEVICE_CHATS_PER_PROMPT : asking.search != null && isAboutChannels() ? Integer.MAX_VALUE : DIGEST_MAX_CHATS, Math.max(1, target.maxParts) * portions, target.isDevice);
            int maxGroups = getMaxGroups(target) > 1 ? getMaxGroups(target) * portions : 1;
            for (var source : group) {
                chats.add(new SummaryPrompt.Chat(source.title, source.type, asking.search != null ? SummaryPrompt.keepBest(source.entries, asking.ranks, limits.times(maxGroups)) : source.entries, selfName));
            }
            var parts = new ArrayList<Part>();
            var messages = MessageGroups.split(chats, TimeZone.getDefault(), limits, maxGroups, false);
            if (!messages.isEmpty()) {
                var toGroup = AiPrompts.question(getLanguage(), selfName, several, personal, searched, MessageGroups.Stage.GROUP);
                var ofNotes = AiPrompts.withInstructions(AiPrompts.question(getLanguage(), selfName, several, personal, searched, MessageGroups.Stage.NOTES), NekoConfig.aiSummaryInstructions, target.isDevice, false);
                parts.add(new Part(target, ofNotes, before, after,
                        new GroupReader(target, messages, Collections.nCopies(messages.size(), toGroup), before, after, again)).with(today, false));
                return parts;
            }
            for (var prompt : SummaryPrompt.buildAll(chats, TimeZone.getDefault(), limits)) {
                if (prompt.chats > 0) {
                    parts.add(new Part(target, system, before, after, prompt, chats).with(today, again));
                }
            }
            return parts;
        }

        /** What this model has answered before. The answer of another one can be about chats that it must not get. */
        private ArrayList<AiPrompts.Asked> getAsked(AiClient.Target target) {
            var asked = new ArrayList<AiPrompts.Asked>();
            for (var question : questions) {
                if (question == asking) {
                    break;
                }
                if (question.webAnswer != null) {
                    // nothing of the chats is in it, so every model may have it
                    asked.add(new AiPrompts.Asked(question.text, MessageMarks.plain(question.webAnswer), ""));
                    continue;
                }
                var answer = new StringBuilder();
                var found = question.getFound();
                if (found.isEmpty() && question.error == null && question.askedOf.contains(target.key)) {
                    // the next one can still go on with it
                    answer.append("Nothing has been found.\n");
                }
                for (var part : found) {
                    if (part.target.key.equals(target.key)) {
                        answer.append(MessageMarks.plain(AiPrompts.withoutNoAnswer(part.answer))).append('\n');
                    }
                }
                if (answer.length() > 0) {
                    // the user can have chosen another time for the next one
                    asked.add(new AiPrompts.Asked(question.text, answer.toString(), question.search == null ? "" : AiPrompts.getAskedTime(question.search.getToldTime(), TimeZone.getDefault())));
                }
            }
            return asked;
        }

        private static String describeGroups(Question question) {
            var titles = new ArrayList<>(question.groupTitles);
            String names = TextUtils.join(", ", titles.subList(0, Math.min(MAX_GROUP_TITLES, titles.size())));
            return LocaleController.formatString(titles.size() > MAX_GROUP_TITLES ? R.string.AiFindGroupsReadMore : R.string.AiFindGroupsRead, question.groupsRead, names, titles.size() - MAX_GROUP_TITLES);
        }

        private void showAnswer() {
            var question = asking;
            if (question.search != null) {
                if (question.getFound().isEmpty() && question.partError != null) {
                    // the answer can be in what this model has not read: another try asks only it
                    fail(question.partError, this::requestSummary);
                    return;
                }
                question.addRead();
                if (question.getFound().isEmpty() && question.search.canGoOn()) {
                    var read = new ArrayList<SummaryPrompt.Entry>();
                    for (var part : question.parts) {
                        read.addAll(part.prompt.included);
                    }
                    question.search.setRead(read);
                    // other words can find it
                    question.clear();
                    question.search.find();
                    return;
                }
                if (question.read > 0 && question.search.getCount() != null) {
                    addNote(describeRead(question.read, question.search.getCount(), question.readFrom, question.readTo));
                }
                if (question.groupsRead > 0) {
                    addNote(describeGroups(question));
                }
                String searched = question.search.describe();
                if (!searched.isEmpty()) {
                    addNote(LocaleController.formatString(R.string.AiAskSearched, searched));
                }
                if (question.search instanceof PostSearch posts) {
                    if (posts.describeGroups() != null) {
                        addNote(LocaleController.formatString(question.groupsRead > 0 ? R.string.AiFindGroupsSearched : R.string.AiFindGroupsNothing, posts.describeGroups()));
                    } else if (posts.isWithoutGroups()) {
                        addNote(LocaleController.getString(R.string.AiFindGroupsNoSubject));
                    } else if (NekoConfig.aiSearchGroups && !AiClient.getTarget(NekoConfig.AI_CHATS_GROUPS).isReady()) {
                        addNote(LocaleController.getString(R.string.AiFindGroupsNoModel));
                    }
                }
                if (question.search.isCut()) {
                    addNote(LocaleController.getString(R.string.AiAskChannelsWait));
                }
                if (lostVoices > 0) {
                    addNote(LocaleController.formatString(R.string.AiVoicesLost, lostVoices));
                }
                if (kind == KIND_QUESTIONS) {
                    keep();
                }
            }
            endQuestion();
            present(presentedError, presentedRetry, getPosition(question));
        }

        /** The answer is not in the summary, or not in this topic. */
        private void searchInstead(Question question) {
            if (startQuestion(question)) {
                renewTargets();
                question.everywhere = question.search != null;
                question.clear();
                search(question);
            }
        }

        private void appendQuestion(SpannableStringBuilder text, Question question) {
            getActions(question).appendQuestion(text, question.text, window.getView());
            text.append("\n");
            if (question.status != null) {
                appendGray(text, question.status);
                if (question.previous != null) {
                    text.append("\n");
                    appendAnswer(text, question.previous);
                }
                return;
            }
            if (question.error != null) {
                text.append(question.error).append("  ");
                SummaryBottomSheet.appendAction(text, R.string.Retry, () -> ask(question));
                appendPlanUsage(text, question);
                appendPosts(text, question);
                return;
            }
            if (!question.failure.isEmpty()) {
                QuestionActions.appendFailure(text, question.failure, question.planLimit, fragment.getResourceProvider());
            }
            appendAnswer(text, question);
            if (asking == null && question == questions.get(questions.size() - 1)) {
                getActions(question).appendLast(text, this::clearQuestions, window.getView());
            }
        }

        private void appendAnswer(SpannableStringBuilder text, Question question) {
            if (question.web != null) {
                text.append(question.webAnswer == null ? "" : MessageMarks.plain(question.webAnswer));
                WebQuestion.appendSources(text, question.webSources, window.getView());
                text.append("\n");
                appendGray(text, question.note);
                return;
            }
            var found = question.getFound();
            boolean first = true;
            for (var part : found) {
                var entries = new HashMap<Integer, SummaryPrompt.Entry>();
                for (var entry : part.prompt.included) {
                    entries.put(entry.number, entry);
                }
                entries.remove(0);
                boolean marked = People.isMarked(part.answer);
                for (var line : MessageMarks.parseAnswer(AiPrompts.withoutNoAnswer(part.answer), entries.keySet())) {
                    text.append(first ? "" : "\n");
                    first = false;
                    appendLine(text, line, entries, Collections.emptySet(), marked);
                }
            }
            if (found.isEmpty()) {
                text.append(LocaleController.getString(question.search == null ? R.string.AiAskNotFound : question.getPosts().isEmpty() ? R.string.AiAskNotFoundChat : R.string.AiFindPostsNoAnswer));
                boolean isTopic = sources.size() == 1 && sources.get(0).topicId != 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-sources.get(0).dialogId));
                if (question.search == null ? kind == KIND_CHAT : isTopic && !question.everywhere) {
                    text.append("  ");
                    SummaryBottomSheet.appendAction(text, R.string.AiAskWholeChat, () -> searchInstead(question));
                }
                if (question.search != null && question.search.getTime() != null) {
                    getActions(question).appendAllTime(text, window.getView(), () -> repeat(question, null));
                }
            }
            appendPosts(text, question);
            // the window shows the one for the next question
            String time = question.search == null ? "" : QuestionActions.describeTime(question.search.getTime(), question.period, question.from, !question.timed && (kind != KIND_QUESTIONS || Objects.equals(question.period, period)));
            if (!time.isEmpty()) {
                int start = text.length();
                text.append("\n");
                appendGray(text, time);
                SummaryBottomSheet.setNotCopied(text, start);
            }
            if (!question.note.isEmpty()) {
                text.append("\n");
                appendGray(text, question.note);
            }
        }

        /** Everything that the searches have found: the answer can be wrong, or the user looks for the post itself. */
        private void appendPosts(SpannableStringBuilder text, Question question) {
            var posts = question.getPosts();
            if (!posts.isEmpty()) {
                text.append("\n");
                SummaryBottomSheet.appendAction(text, LocaleController.formatString(R.string.AiFindPostsAll, posts.size()), () -> openPosts(question.text, posts));
                text.append("  ·  ");
                SummaryBottomSheet.appendAction(text, R.string.AiFindPostsDigest, () -> openDigest(question));
                text.append("  ·  ");
                SummaryBottomSheet.appendAction(text, R.string.AiFindPostsDaily, () -> addDigest(question));
            }
        }

        /** Not only an answer but everything that the channels write about it. */
        private void openDigest(Question question) {
            var from = fragment;
            if (isShown(from) && asking == null) {
                hideWindow();
                summarizeFound(from, question.text, question.period, question.timed);
            }
        }

        private void addDigest(Question question) {
            var from = fragment;
            if (isShown(from)) {
                leaves = true;
                hideWindow();
                from.presentFragment(new NekoDigestSettingsActivity(DailyDigest.createAbout(account, question.text)).turnOnAtOnce());
            }
        }

        private void openPosts(String point, List<PostSearch.Post> posts) {
            var context = fragment == null ? null : fragment.getParentActivity();
            if (context == null) {
                return;
            }
            var controller = MessagesController.getInstance(account);
            var rows = new ArrayList<SourcesBottomSheet.Source>();
            for (var post : posts) {
                String text = post.text.trim();
                if (!post.others.isEmpty()) {
                    var titles = new ArrayList<String>();
                    for (long other : post.others) {
                        titles.add(getDialogTitle(controller, other));
                    }
                    text = LocaleController.formatString(R.string.AiFindPostsAlso, TextUtils.join(", ", titles)) + "\n" + text;
                }
                rows.add(new SourcesBottomSheet.Source(getDialogTitle(controller, post.dialogId), 0, LocaleController.formatShortDate(post.date), text, () -> openMessage(post.dialogId, 0, post.id)));
            }
            window.getView().showChild(new SourcesBottomSheet(context, fragment.getResourceProvider(), point, rows, noforwards));
        }

        private void appendGray(SpannableStringBuilder text, String note) {
            SummaryBottomSheet.appendGray(text, note, 13, fragment.getResourceProvider());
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
                boolean marked = People.isMarked(part.answer);
                if (part.byTopics) {
                    boolean first = true;
                    for (var line : MessageMarks.parseTopics(part.answer, entries.keySet())) {
                        rest.append(rest.length() == 0 ? "" : first ? "\n\n" : "\n");
                        first = false;
                        appendDigestLine(rest, line, entries, marked, true);
                    }
                    continue;
                }
                var popular = getPopular(part.prompt);
                var answer = MessageMarks.parse(part.answer, entries.keySet(), popular, main, other);
                for (var line : answer.top) {
                    if (!hasTop) {
                        hasTop = true;
                        appendHeading(text, main, false);
                    }
                    text.append("\n");
                    appendLine(text, line, entries, popular, marked);
                }
                for (var line : answer.rest) {
                    // the parts of one chat go on in time, the others are about other chats
                    rest.append(rest.length() == 0 ? "" : kind != KIND_CHAT && line == answer.rest.get(0) ? "\n\n" : "\n");
                    if (kind == KIND_CHAT) {
                        appendLine(rest, line, entries, Collections.emptySet(), marked);
                    } else {
                        appendDigestLine(rest, line, entries, marked, false);
                    }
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

        /** @param byChats the links of a point are the names of the chats */
        private void appendDigestLine(SpannableStringBuilder text, MessageMarks.Line line, Map<Integer, SummaryPrompt.Entry> entries, boolean marked, boolean byChats) {
            int start = text.length();
            appendLine(text, line, entries, Collections.emptySet(), marked, byChats);
            if (MessageMarks.isHeading(line)) {
                text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        /** The senders of the chats that a line is about: people from two chats can have one name. */
        private Collection<People.Person> getPeople(MessageMarks.Line line, Map<Integer, SummaryPrompt.Entry> entries) {
            var chats = new HashSet<Long>();
            var authors = new HashSet<Long>();
            for (int source : line.sources) {
                chats.add(entries.get(source).dialogId);
                authors.add(entries.get(source).senderId);
            }
            var people = new LinkedHashSet<People.Person>();
            long self = UserConfig.getInstance(account).getClientUserId();
            people.add(new People.Person(self, selfName, authors.contains(self)));
            for (var entry : entries.values()) {
                if (!entry.own && entry.name != null && (chats.isEmpty() || chats.contains(entry.dialogId))) {
                    people.add(new People.Person(entry.senderId, entry.name, authors.contains(entry.senderId)));
                }
            }
            return people;
        }

        private void openPerson(long id) {
            var from = fragment;
            if (isShown(from) && hasProfile(from, id)) {
                leaves = true;
                hideWindow();
                from.presentFragment(ProfileActivity.of(id));
            }
        }

        /** A point with the figures of the popular message and with links to its messages. A tap on it opens the message, or the list of them. */
        private void appendLine(SpannableStringBuilder text, MessageMarks.Line line, Map<Integer, SummaryPrompt.Entry> entries, Set<Integer> popular, boolean marked) {
            appendLine(text, line, entries, popular, marked, false);
        }

        /** @param byChats the links are the names of the chats and not the time */
        private void appendLine(SpannableStringBuilder text, MessageMarks.Line line, Map<Integer, SummaryPrompt.Entry> entries, Set<Integer> popular, boolean marked, boolean byChats) {
            int start = text.length();
            SummaryBottomSheet.appendNamed(text, line.text, getPeople(line, entries), marked, fragment, this::openPerson);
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
            var messages = new ArrayList<SummaryPrompt.Entry>();
            for (int source : line.sources) {
                messages.add(entries.get(source));
            }
            appendTimes(text, messages, ConnectionsManager.getInstance(account).getCurrentTime(), byChats ? this::getLabel : null, this::openMessage);
            text.setSpan(new SummaryBottomSheet.ActionSpan(false, () -> openMessages(line.text, messages)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private void openMessages(String point, List<SummaryPrompt.Entry> messages) {
            if (fragment != null) {
                showSources(fragment, window.getView(), point, messages, noforwards, ConnectionsManager.getInstance(account).getCurrentTime(), this::getSenderName, this::openMessage);
            }
        }

        private String formatTime(SummaryPrompt.Entry entry) {
            return UnreadSummaryHelper.formatTime(entry.date, ConnectionsManager.getInstance(account).getCurrentTime());
        }

        /** The name of the chat, short enough for a link. */
        private String getLabel(SummaryPrompt.Entry entry) {
            String name = getShortName(getChatTitle(entry));
            return name.isEmpty() ? formatClock(entry.date) : name;
        }

        private String getChatTitle(SummaryPrompt.Entry entry) {
            for (var source : sources) {
                if (source.dialogId == entry.dialogId && source.topicId == entry.topicId) {
                    return source.title;
                }
            }
            return getDialogTitle(MessagesController.getInstance(account), entry.dialogId);
        }

        /** Posts of a channel have no sender. */
        private String getSenderName(SummaryPrompt.Entry entry) {
            if (entry.own) {
                return LocaleController.getString(R.string.FromYou);
            }
            if (!TextUtils.isEmpty(entry.sender)) {
                return entry.sender;
            }
            return getChatTitle(entry);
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
            var chat = getChat();
            if (chat != null) {
                closeWindow();
                if (newestId > 0) {
                    chat.scrollToMessageId(newestId, 0, true, 0, true, 0);
                }
            }
        }

        /** The window goes into the bar. Without one it closes and the summary is kept: the button of the chat brings it back, a list of chats shows it again on return. */
        private void openMessage(SummaryPrompt.Entry entry) {
            openMessage(entry.dialogId, entry.topicId, entry.id);
        }

        private void openMessage(long dialogId, long topicId, int id) {
            var from = fragment;
            if (!isShown(from)) {
                return;
            }
            var chat = kind != KIND_DIGEST && isChat(from, dialogId, topicId) ? (ChatActivity) from : null;
            leaves = chat == null;
            hideWindow();
            if (chat != null) {
                onChatClosed(account, sources.get(0).dialogId, kind == KIND_TOPICS ? 0 : sources.get(0).topicId);
                left = kind == KIND_QUESTIONS || once;
                chat.scrollToMessageId(id, 0, true, 0, true, 0);
                chat.updateUnreadSummaryButton(true);
                return;
            }
            UnreadSummaryHelper.openMessage(from, dialogId, topicId, id);
        }

        /** A line under the summary and not a question in front of it: the summary is there without an answer. */
        private void appendLimitHint(SpannableStringBuilder notes, AiClient.Target target) {
            notes.append(notes.length() == 0 ? "" : "\n").append(LocaleController.formatString(R.string.AiSummaryTooLong, target.getTitle())).append("\n");
            SummaryBottomSheet.appendAction(notes, R.string.AiSummaryTooLongSave, () -> {
                target.saveLimit();
                limited = null;
                limitSaved = true;
                present(null, null, -1);
            });
            notes.append(" · ");
            SummaryBottomSheet.appendAction(notes, R.string.AiSummaryTooLongLater, () -> {
                limited = null;
                present(null, null, -1);
            });
            notes.append(" · ");
            SummaryBottomSheet.appendAction(notes, R.string.AiSummaryTooLongNever, () -> {
                NekoConfig.hideAiLimitHint(target.key);
                limited = null;
                present(null, null, -1);
            });
        }

        /** After the text about the used up limit. */
        private void appendPlanUsage(SpannableStringBuilder text, Portion portion) {
            if (portion != null && portion.planLimit) {
                SummaryBottomSheet.appendPlanUsage(text);
            }
        }

        private void fail(String message, Runnable retry) {
            if (window != null) {
                window.setFailed();
            }
            if (TextUtils.isEmpty(message)) {
                message = LocaleController.getString(R.string.ErrorOccurred);
            }
            if (asking != null) {
                var question = asking;
                question.error = message;
                endQuestion();
                present(presentedError, presentedRetry, getPosition(restore(question)));
            } else if (window == null) {
                finishInBackground(message);
            } else if (shown.isEmpty()) {
                var text = new SpannableStringBuilder(message);
                appendPlanUsage(text, portion);
                window.showError(text, retry);
            } else {
                // the summary of the newer messages stays
                present(message, retry, -1);
            }
        }
    }
}

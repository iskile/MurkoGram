package tw.nekomimi.nekogram.summary;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.helpers.PasscodeHelper;

/**
 * Looks for the words of the subscriptions, see {@link Watch}, in every new message, and tells about the ones that fit,
 * also from muted chats. What comes while the app runs is read at once. What the app has missed, and the channels that
 * the user has not joined, are read from time to time: by a job, or by {@link WatchService} if the user does not want to
 * wait. UI thread.
 */
public final class Watcher {

    public static final String ACTION_OPEN = "com.tmessages.openwatch";
    private static final String EXTRA_ID = "watch";
    private static final String EXTRA_DIALOG = "dialog";
    private static final String EXTRA_MESSAGE = "message";

    private static final String CHANNEL = "ai_watch_";
    private static final String CHANNEL_GROUP = "ai_watches";
    // of the notifications, together with the id of the subscription
    private static final String TAG = "watch";
    private static final int SUMMARY_ID = 0;
    // of one subscription at a time
    private static final int MAX_NOTIFICATIONS = 8;
    private static final int JOB_ID = 73100;
    // the system does not repeat a job more often
    private static final int MIN_JOB_MINUTES = 15;
    private static final long MINUTE_MS = 60 * 1000L;

    private static final int PAGE = 100;
    // of one chat in one check
    private static final int MAX_PAGES = 3;
    private static final int MAX_CHATS = 60;
    // some messages of a channel are deleted before they come; more missing ones have been lost on the way
    private static final int MAX_GAP = 20;
    private static final int PAUSE_MS = 150;
    private static final int REQUEST_TIMEOUT_MS = 30 * 1000;
    // otherwise the connection of an app in the background is closed after ten seconds
    private static final int KEEP_NETWORK_MS = 5000;

    // the same news from another channel
    private static final int COPY_SECONDS = 10 * 60;

    private static final int CHECK_DELAY_MS = 1500;
    private static final int MAX_CHECKED = 10;

    private static final int TICK_MS = 500;
    private static final int READY_TICKS = 100;
    private static final int SETTLED_TICKS = 5;

    private static final int TEST_CHATS = 15;
    private static final int TEST_SEARCHES = 4;
    private static final int TEST_FOUND = 50;
    private static final int TEST_REJECTED = 20;

    private static final int MAX_TITLE = 40;

    private static final int OPEN_TRIES = 60;
    private static final int OPEN_DELAY_MS = 200;

    private static String stored;
    private static ArrayList<Watch> watches = new ArrayList<>();
    private static final HashSet<Integer> observed = new HashSet<>();
    // the push connection of Telegram is on because of a subscription
    private static boolean connected;
    // the messages that fit, by the subscription: history brings some of them again
    private static final LinkedHashSet<String> seen = new LinkedHashSet<>();

    private static final NotificationCenter.NotificationCenterDelegate listener = (id, account, args) -> {
        if (id == NotificationCenter.didReceiveNewMessages && !(Boolean) args[2] && (args.length < 4 || (Integer) args[3] == ChatActivity.MODE_DEFAULT)) {
            @SuppressWarnings("unchecked") var messages = (ArrayList<MessageObject>) args[1];
            onNewMessages(account, (Long) args[0], messages);
        }
    };

    private Watcher() {
    }

    // --- settings ---

    private static synchronized ArrayList<Watch> getAll() {
        if (!NekoConfig.aiWatches.equals(stored)) {
            stored = NekoConfig.aiWatches;
            watches = Watch.read(stored);
        }
        return watches;
    }

    private static synchronized void saveAll() {
        stored = Watch.write(watches);
        NekoConfig.setAiWatches(stored);
    }

    /** The subscriptions of this account. */
    public static ArrayList<Watch> getWatches(int account) {
        long user = UserConfig.getInstance(account).getClientUserId();
        var result = new ArrayList<Watch>();
        for (var watch : getAll()) {
            if (watch.user == user) {
                result.add(watch);
            }
        }
        return result;
    }

    /** Null if it has been deleted. */
    public static Watch find(int id) {
        for (var watch : getAll()) {
            if (watch.id == id) {
                return watch;
            }
        }
        return null;
    }

    /** A new one, in the list after the first {@link #save}. */
    public static Watch create(int account) {
        return new Watch(Watch.nextId(getAll()), UserConfig.getInstance(account).getClientUserId());
    }

    /** It can be read: one of the own chats, or a public channel. */
    public static boolean canRead(int account, long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId) || dialogId == 0) {
            return false;
        }
        if (dialogId > 0) {
            return true;
        }
        var chat = MessagesController.getInstance(account).getChat(-dialogId);
        return chat != null && (!ChatObject.isNotInChat(chat) || isPublicChannel(chat));
    }

    private static boolean isPublicChannel(TLRPC.Chat chat) {
        return ChatObject.isChannel(chat) && !TextUtils.isEmpty(ChatObject.getPublicUsername(chat));
    }

    /** The chat becomes the only one that the new subscription is about. */
    public static void setChat(int account, Watch watch, long dialogId, long topicId) {
        var chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
        if (chat != null && ChatObject.isNotInChat(chat) && isPublicChannel(chat)) {
            watch.own = Watch.OWN_NONE;
            watch.channels.add(new Watch.Channel(chat.id, chat.access_hash, ChatObject.getPublicUsername(chat), chat.title));
        } else {
            watch.own = Watch.OWN_CHOSEN;
            watch.chats.add(dialogId);
            if (topicId != 0) {
                watch.topics.put(dialogId, topicId);
            }
        }
    }

    /** All the posts of this chat are read for the subscription. */
    public static boolean isRead(int account, Watch watch, long dialogId) {
        var controller = MessagesController.getInstance(account);
        boolean isOwn = dialogId > 0 || !ChatObject.isNotInChat(controller.getChat(-dialogId));
        return watch.findChannel(dialogId) != null || isOwn && !watch.topics.containsKey(dialogId) && isAbout(controller, watch, dialogId);
    }

    /** Asks to allow them. @return false if the subscriptions cannot tell about anything yet */
    public static boolean checkNotifications(BaseFragment fragment) {
        if (NotificationManagerCompat.from(ApplicationLoader.applicationContext).areNotificationsEnabled()) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            fragment.getParentActivity().requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.AiWatchNoNotifications)).setDuration(Bulletin.DURATION_LONG).show();
        return false;
    }

    /** After a change of its settings. */
    public static void save(Watch watch) {
        watch.onRulesChanged();
        if (find(watch.id) == null) {
            getAll().add(watch);
        }
        saveAll();
        update();
    }

    /** After a change of the chats: what the new ones had before does not count. */
    public static void saveChats(int account, Watch watch) {
        if (watch.on) {
            watch.since = ConnectionsManager.getInstance(account).getCurrentTime();
        }
        save(watch);
    }

    /** What comes from now on counts. */
    public static void turnOn(int account, Watch watch) {
        watch.on = true;
        watch.since = ConnectionsManager.getInstance(account).getCurrentTime();
        watch.checked = System.currentTimeMillis();
        save(watch);
    }

    public static void turnOff(Watch watch) {
        watch.on = false;
        save(watch);
    }

    public static void delete(Watch watch) {
        getAll().remove(watch);
        saveAll();
        update();
        WatchPosts.clear(watch.id);
        cancelNotifications(watch);
        if (Build.VERSION.SDK_INT >= 26) {
            getNotificationManager().deleteNotificationChannel(CHANNEL + watch.id);
        }
    }

    /** The name, or what tells it from the others. */
    public static String getTitle(Watch watch) {
        if (!watch.name.isEmpty()) {
            return watch.name;
        }
        String title = !watch.interest.isEmpty() ? watch.interest : !watch.words.isEmpty() ? String.join(", ", watch.words.get(0)) : String.join(", ", watch.files);
        title = title.trim().replaceAll("\\s+", " ");
        if (title.isEmpty()) {
            return LocaleController.getString(R.string.AiWatch);
        }
        return title.codePointCount(0, title.length()) <= MAX_TITLE ? title : title.substring(0, title.offsetByCodePoints(0, MAX_TITLE)).trim() + "…";
    }

    /** The user of the subscriptions leaves: nothing about the chats stays on the phone. */
    public static void onLogout(int account) {
        long user = UserConfig.getInstance(account).getClientUserId();
        AndroidUtilities.runOnUIThread(() -> {
            for (var watch : new ArrayList<>(getAll())) {
                if (watch.user == user) {
                    delete(watch);
                }
            }
            WatchPosts.forgetUser(user);
        });
    }

    private static int getAccount(Watch watch) {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            var config = UserConfig.getInstance(account);
            if (config.isClientActivated() && config.getClientUserId() == watch.user) {
                return account;
            }
        }
        return -1;
    }

    /** The ones that work now. A hidden account must not show itself, as with the messages. */
    private static ArrayList<Watch> getActive(int account) {
        var active = new ArrayList<Watch>();
        if (UserConfig.getInstance(account).isClientActivated() && !PasscodeHelper.isAccountHidden(account)) {
            for (var watch : getWatches(account)) {
                if (watch.on && watch.hasRules()) {
                    active.add(watch);
                }
            }
        }
        return active;
    }

    /** The connection has to stay while the app is closed. Can be called before the accounts are known. */
    public static boolean needsConnection() {
        for (var watch : Watch.read(NekoConfig.aiWatches)) {
            if (watch.on && watch.isInstant()) {
                return true;
            }
        }
        return false;
    }

    static ArrayList<Watch> getInstant() {
        var instant = new ArrayList<Watch>();
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            for (var watch : getActive(account)) {
                if (watch.isInstant()) {
                    instant.add(watch);
                }
            }
        }
        return instant;
    }

    /** The accounts are known. */
    public static void onAppStart() {
        AndroidUtilities.runOnUIThread(Watcher::update);
    }

    /** The app is on the screen: now the system lets the service start, it does not always do so in the background. */
    public static void onResume() {
        if (needsConnection() && !WatchService.isRunning()) {
            onAppStart();
        }
    }

    /** Listens, checks and stays connected as the subscriptions need it. */
    public static void update() {
        int minutes = Integer.MAX_VALUE;
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            var active = getActive(account);
            for (var watch : active) {
                minutes = Math.min(minutes, Math.max(MIN_JOB_MINUTES, watch.minutes));
            }
            if (!active.isEmpty() && observed.add(account)) {
                NotificationCenter.getInstance(account).addObserver(listener, NotificationCenter.didReceiveNewMessages);
            } else if (active.isEmpty() && observed.remove(account)) {
                NotificationCenter.getInstance(account).removeObserver(listener, NotificationCenter.didReceiveNewMessages);
            }
            if (PasscodeHelper.isAccountHidden(account)) {
                for (var watch : getWatches(account)) {
                    cancelNotifications(watch);
                }
            }
        }
        boolean needed = needsConnection();
        if (needed != connected) {
            connected = needed;
            for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                if (UserConfig.getInstance(account).isClientActivated()) {
                    var connections = ConnectionsManager.getInstance(account);
                    connections.setPushConnectionEnabled(connections.isPushConnectionEnabled());
                }
            }
        }
        schedule(minutes);
        WatchService.update(!getInstant().isEmpty());
    }

    private static void schedule(int minutes) {
        var context = ApplicationLoader.applicationContext;
        var scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        try {
            if (minutes == Integer.MAX_VALUE) {
                scheduler.cancel(JOB_ID);
                return;
            }
            long period = minutes * MINUTE_MS;
            for (var job : scheduler.getAllPendingJobs()) {
                if (job.getId() == JOB_ID && job.getIntervalMillis() == period) {
                    // a new one would start to count again
                    return;
                }
            }
            scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, Job.class)).setPeriodic(period).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // --- the messages ---

    private static boolean isAbout(MessagesController controller, Watch watch, long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId)) {
            return false;
        }
        if (watch.findChannel(dialogId) != null) {
            return true;
        }
        return switch (watch.own) {
            case Watch.OWN_ALL -> true;
            case Watch.OWN_CHANNELS -> dialogId < 0 && ChatObject.isChannelAndNotMegaGroup(controller.getChat(-dialogId));
            case Watch.OWN_CHOSEN -> watch.chats.contains(dialogId);
            default -> false;
        };
    }

    private static void onNewMessages(int account, long dialogId, List<MessageObject> messages) {
        var controller = MessagesController.getInstance(account);
        var about = new ArrayList<Watch>();
        for (var watch : getActive(account)) {
            if (isAbout(controller, watch, dialogId)) {
                about.add(watch);
            }
        }
        if (about.isEmpty()) {
            return;
        }
        long user = UserConfig.getInstance(account).getClientUserId();
        int read = WatchPosts.getReadId(user, dialogId);
        int first = Integer.MAX_VALUE;
        int last = 0;
        for (var message : messages) {
            if (message.getId() > 0) {
                first = Math.min(first, message.getId());
                last = Math.max(last, message.getId());
            }
        }
        // otherwise the next check reads what is between them; only channels and supergroups number their own messages
        if (read > 0 && last > 0 && (!ChatObject.isChannel(controller.getChat(-dialogId)) || first <= read + MAX_GAP)) {
            WatchPosts.setReadId(user, dialogId, last);
            saveRead(user);
        }
        look(account, about, dialogId, messages);
    }

    private static final Runnable saveAllRead = () -> {
        for (int account : observed) {
            WatchPosts.saveRead(UserConfig.getInstance(account).getClientUserId());
        }
    };

    private static void saveRead(long user) {
        AndroidUtilities.cancelRunOnUIThread(saveAllRead);
        AndroidUtilities.runOnUIThread(saveAllRead, 5000);
    }

    /** Everything that can be read in a message. */
    private static String getText(MessageObject messageObject) {
        var message = messageObject.messageOwner;
        if (message instanceof TLRPC.TL_messageService) {
            return "";
        }
        if (message.rich_message != null) {
            return RichMessageText.of(message.rich_message);
        }
        String text = UnreadSummaryHelper.getText(message);
        if (messageObject.isPoll()) {
            return AccountInstance.getInstance(messageObject.currentAccount).getMessageHelper().getMessagePlainText(messageObject) + "\n" + text;
        }
        return text;
    }

    private static String getFile(MessageObject messageObject) {
        var document = messageObject.getDocument();
        String name = document == null || messageObject.isSticker() || messageObject.isAnimatedSticker() ? null : messageObject.getDocumentName();
        return name == null ? "" : name;
    }

    private static WatchPosts.Post createPost(int account, Watch watch, long dialogId, MessageObject message, String text, String file, String words) {
        var channel = watch.findChannel(dialogId);
        String chat = UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(account), dialogId);
        if (chat.isEmpty() && channel != null) {
            chat = channel.title();
        }
        String shown = file.isEmpty() ? text : text.isEmpty() ? file : file + "\n" + text;
        return new WatchPosts.Post(dialogId, getTopicId(account, dialogId, message), message.getId(), message.messageOwner.date, chat, channel == null ? "" : channel.username(), shown, words, WatchPosts.State.FITS, WatchPosts.Post.UNKNOWN);
    }

    private static long getTopicId(int account, long dialogId, MessageObject message) {
        return dialogId < 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-dialogId)) ? MessageObject.getTopicId(account, message.messageOwner, true) : 0;
    }

    private static boolean isInTopic(int account, Watch watch, long dialogId, MessageObject message) {
        var topic = watch.topics.get(dialogId);
        return topic == null || topic == getTopicId(account, dialogId, message);
    }

    private static void look(int account, List<Watch> about, long dialogId, List<MessageObject> messages) {
        for (var watch : about) {
            var found = new ArrayList<WatchPosts.Post>();
            for (var message : messages) {
                if (message.messageOwner == null || message.isOut() || message.getId() <= 0 || message.messageOwner.date < watch.since || !isInTopic(account, watch, dialogId, message)) {
                    continue;
                }
                String text = getText(message);
                String file = getFile(message);
                var match = watch.match(text, file, watch.local.contains(dialogId));
                if (!match.isFound() || !seen.add(watch.id + "_" + dialogId + "_" + message.getId())) {
                    continue;
                }
                while (seen.size() > 1000) {
                    seen.remove(seen.iterator().next());
                }
                var post = createPost(account, watch, dialogId, message, text, file, match.words());
                if (!isKnown(watch, post, found)) {
                    found.add(post);
                }
            }
            if (found.isEmpty()) {
                continue;
            }
            if (watch.ai) {
                checkLater(account, watch, found);
            } else {
                tell(account, watch, found);
            }
        }
    }

    /** It has been told already, or another channel has told the same some minutes ago. */
    private static boolean isKnown(Watch watch, WatchPosts.Post post, List<WatchPosts.Post> found) {
        var others = new ArrayList<>(found);
        others.addAll(WatchPosts.get(watch.id));
        for (var other : others) {
            if (other.isSame(post.dialogId(), post.id())) {
                return true;
            }
            // an all-clear can have nearly the same text as the alarm before it, but not the same words
            if (other.dialogId() != post.dialogId() && other.state() != WatchPosts.State.REJECTED && other.words().equalsIgnoreCase(post.words()) && Math.abs(other.date() - post.date()) < COPY_SECONDS && !post.text().isEmpty() && TextCopies.isCopy(other.text(), post.text())) {
                return true;
            }
        }
        return false;
    }

    // --- a model reads what has been found ---

    private record Batch(int account, Watch watch, AiClient.Target target, List<WatchPosts.Post> posts) {
    }

    private static final ArrayDeque<Batch> waiting = new ArrayDeque<>();
    private static AiClient.Task checking;
    private static Batch checkingBatch;
    private static final Runnable checkNext = Watcher::checkNext;
    // there is only some time for all that waits: a model on the phone could need it for the decisions alone
    private static final long DECIDING_MS = 60_000;
    private static long checkingSince;

    /** Null if no model can do it now. */
    private static AiClient.Target getTarget(int account, Watch watch, long dialogId) {
        var controller = MessagesController.getInstance(account);
        var target = UnreadSummaryHelper.getTarget(controller, watch.findChannel(dialogId) != null ? UnreadSummaryHelper.ALL_CHANNELS : dialogId);
        if (!LaunchActivity.isResumed) {
            target = DailyDigest.getBackgroundTarget(target);
        }
        return target == null || !target.isReady() ? null : target;
    }

    private static void checkLater(int account, Watch watch, List<WatchPosts.Post> posts) {
        for (var post : posts) {
            var target = getTarget(account, watch, post.dialogId());
            Batch batch = null;
            for (var other : waiting) {
                // a post must not be able to talk the model out of the posts of other chats
                if (other.watch == watch && other.posts.size() < MAX_CHECKED && other.posts.get(0).dialogId() == post.dialogId() && (target == null ? other.target == null : other.target != null && other.target.key.equals(target.key))) {
                    batch = other;
                }
            }
            if (batch == null) {
                batch = new Batch(account, watch, target, new ArrayList<>());
                waiting.add(batch);
            }
            batch.posts.add(post);
        }
        AndroidUtilities.cancelRunOnUIThread(checkNext);
        // some more can come together with them
        AndroidUtilities.runOnUIThread(checkNext, CHECK_DELAY_MS);
    }

    private static boolean isChecking() {
        return checking != null || !waiting.isEmpty();
    }

    /** The app can be closed before the model answers, and these posts are not read again. */
    private static void tellUnchecked() {
        if (checking != null) {
            checking.cancel();
            checking = null;
            waiting.addFirst(checkingBatch);
            checkingBatch = null;
        }
        AndroidUtilities.cancelRunOnUIThread(checkNext);
        checkingSince = 0;
        while (!waiting.isEmpty()) {
            var batch = waiting.poll();
            tell(batch.account, batch.watch, getUnchecked(batch.posts));
        }
    }

    private static void checkNext() {
        if (checking != null) {
            return;
        }
        var batch = waiting.poll();
        if (batch == null) {
            checkingSince = 0;
            return;
        }
        if (checkingSince == 0) {
            checkingSince = SystemClock.elapsedRealtime();
        }
        if (find(batch.watch.id) != batch.watch || !batch.watch.on) {
            // the user has changed their mind
            checkNext();
            return;
        }
        checkingBatch = batch;
        checking = check(batch.watch, batch.target, batch.posts, SystemClock.elapsedRealtime() - checkingSince < DECIDING_MS, checked -> {
            checking = null;
            checkingBatch = null;
            var fitting = getFitting(checked);
            if (!fitting.isEmpty()) {
                tell(batch.account, batch.watch, fitting);
            }
            var rejected = new ArrayList<WatchPosts.Post>();
            for (var post : checked) {
                if (post.state() == WatchPosts.State.REJECTED) {
                    rejected.add(post);
                }
            }
            if (!rejected.isEmpty() && find(batch.watch.id) == batch.watch) {
                WatchPosts.add(batch.watch.id, rejected);
            }
            checkNext();
        });
    }

    private static List<WatchPosts.Post> getFitting(List<WatchPosts.Post> checked) {
        var fitting = new ArrayList<>(checked);
        fitting.removeIf(post -> post.state() == WatchPosts.State.REJECTED);
        return fitting;
    }

    /** Gives back all the posts with what is thought of them. Nothing is lost if the model does not answer. */
    private static AiClient.Task check(Watch watch, AiClient.Target target, List<WatchPosts.Post> posts, boolean canDecide, Utilities.Callback<List<WatchPosts.Post>> callback) {
        if (target == null) {
            // there is nobody to ask
            AndroidUtilities.runOnUIThread(() -> callback.run(getUnchecked(posts)));
            return new AiClient.Task();
        }
        // all of them go to the same model
        if (canDecide && DecisionPrompts.canAsk(watch) && Decisions.isAllowed(target, posts.get(0).dialogId())) {
            return decide(watch, target, posts, callback);
        }
        return ask(watch, target, posts, callback);
    }

    /** How sure the fast decisions are about each post. The model of the chat reads the posts that they say nothing about. */
    private static AiClient.Task decide(Watch watch, AiClient.Target target, List<WatchPosts.Post> posts, Utilities.Callback<List<WatchPosts.Post>> callback) {
        var items = new ArrayList<Decisions.Item>();
        for (var post : posts) {
            items.add(new Decisions.Item(DecisionPrompts.wanted(watch, watch.local.contains(post.dialogId())), DecisionPrompts.post(post.chat(), post.text(), post.words())));
        }
        var task = new AiClient.Task[1];
        task[0] = Decisions.ask(target, items, (probabilities, error) -> {
            var checked = new ArrayList<>(posts);
            var left = new ArrayList<Integer>();
            for (int i = 0; i < posts.size(); i++) {
                if (probabilities == null || Double.isNaN(probabilities[i])) {
                    left.add(i);
                    continue;
                }
                int percent = (int) Math.round(probabilities[i] * 100);
                checked.set(i, posts.get(i).with(percent >= watch.sure ? WatchPosts.State.FITS : WatchPosts.State.REJECTED, percent));
            }
            if (left.isEmpty()) {
                callback.run(checked);
                return;
            }
            var others = new ArrayList<WatchPosts.Post>();
            for (int i : left) {
                others.add(posts.get(i));
            }
            task[0].next = ask(watch, target, others, asked -> {
                for (int i = 0; i < left.size(); i++) {
                    checked.set(left.get(i), asked.get(i));
                }
                callback.run(checked);
            });
        });
        return task[0];
    }

    private static AiClient.Task ask(Watch watch, AiClient.Target target, List<WatchPosts.Post> posts, Utilities.Callback<List<WatchPosts.Post>> callback) {
        var questions = new ArrayList<WatchPlan.Post>();
        for (var post : posts) {
            questions.add(new WatchPlan.Post(post.chat(), post.text(), post.words(), watch.local.contains(post.dialogId())));
        }
        String prompt = WatchPlan.checkUser(watch, questions);
        return AiClient.complete(target.forHelp(), WatchPlan.checkSystem(), target.isDevice ? SummaryPrompt.basicPlane(prompt) : prompt, (answer, error) -> {
            var numbers = answer == null ? null : WatchPlan.parseCheck(answer.getText(), posts.size());
            if (numbers == null) {
                if (error != null) {
                    FileLog.e(error);
                }
                callback.run(getUnchecked(posts));
                return;
            }
            var checked = new ArrayList<WatchPosts.Post>();
            for (int i = 0; i < posts.size(); i++) {
                checked.add(numbers.contains(i) ? posts.get(i) : posts.get(i).with(WatchPosts.State.REJECTED));
            }
            callback.run(checked);
        });
    }

    private static List<WatchPosts.Post> getUnchecked(List<WatchPosts.Post> posts) {
        var unchecked = new ArrayList<WatchPosts.Post>();
        for (var post : posts) {
            unchecked.add(post.with(WatchPosts.State.UNCHECKED));
        }
        return unchecked;
    }

    // --- what has been missed ---

    private interface HistoryCallback {
        /** @param messages the newest first, null after an error */
        void onLoaded(ArrayList<MessageObject> messages);
    }

    private static int loadHistory(int account, TLRPC.InputPeer peer, int minId, int offsetId, HistoryCallback callback) {
        var request = new TLRPC.TL_messages_getHistory();
        request.peer = peer;
        request.min_id = minId;
        request.offset_id = offsetId;
        request.limit = PAGE;
        return ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.messages_Messages result)) {
                if (error != null) {
                    FileLog.e("watch: " + error.text);
                }
                callback.onLoaded(null);
                return;
            }
            callback.onLoaded(read(account, result));
        }));
    }

    private static ArrayList<MessageObject> read(int account, TLRPC.messages_Messages result) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(new ArrayList<>(result.users), true);
        controller.putChats(new ArrayList<>(result.chats), true);
        var messages = new ArrayList<MessageObject>();
        for (var message : result.messages) {
            if (!(message instanceof TLRPC.TL_messageEmpty)) {
                messages.add(new MessageObject(account, message, false, false));
            }
        }
        return messages;
    }

    private static TLRPC.InputPeer getPeer(Watch.Channel channel) {
        var peer = new TLRPC.TL_inputPeerChannel();
        peer.channel_id = channel.id();
        peer.access_hash = channel.hash();
        return peer;
    }

    /** Reads the new messages of the chats that did not come by themselves. */
    private static final class Check {
        private final int account;
        private final long user;
        private final List<Watch> about;
        private final Runnable onDone;
        private final LinkedHashMap<Long, TLRPC.InputPeer> chats = new LinkedHashMap<>();
        private int token;
        private int request;
        private boolean stopped;

        Check(int account, List<Watch> about, Runnable onDone) {
            this.account = account;
            this.about = about;
            this.onDone = onDone;
            user = UserConfig.getInstance(account).getClientUserId();
        }

        void start() {
            var controller = MessagesController.getInstance(account);
            for (var watch : about) {
                for (var channel : watch.channels) {
                    chats.put(channel.getDialogId(), getPeer(channel));
                }
            }
            var dialogs = new ArrayList<>(controller.getAllDialogs());
            Collections.sort(dialogs, (a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
            for (var dialog : dialogs) {
                if (chats.size() >= MAX_CHATS) {
                    break;
                }
                if (chats.containsKey(dialog.id) || dialog.top_message <= WatchPosts.getReadId(user, dialog.id)) {
                    continue;
                }
                for (var watch : about) {
                    if (dialog.last_message_date >= watch.since && isAbout(controller, watch, dialog.id)) {
                        chats.put(dialog.id, controller.getInputPeer(dialog.id));
                        break;
                    }
                }
            }
            next();
        }

        private void next() {
            if (stopped) {
                return;
            }
            var chat = chats.isEmpty() ? null : chats.entrySet().iterator().next();
            if (chat == null) {
                WatchPosts.saveRead(user);
                stopped = true;
                onDone.run();
                return;
            }
            chats.remove(chat.getKey());
            load(chat.getKey(), chat.getValue(), WatchPosts.getReadId(user, chat.getKey()), 0, new ArrayList<>(), 0);
        }

        private void load(long dialogId, TLRPC.InputPeer peer, int read, int offsetId, ArrayList<MessageObject> loaded, int page) {
            int current = ++request;
            Runnable timeout = () -> {
                if (current == request && !stopped) {
                    ConnectionsManager.getInstance(account).cancelRequest(token, true);
                    token = 0;
                    request++;
                    next();
                }
            };
            AndroidUtilities.runOnUIThread(timeout, REQUEST_TIMEOUT_MS);
            token = loadHistory(account, peer, read, offsetId, messages -> {
                AndroidUtilities.cancelRunOnUIThread(timeout);
                if (current != request || stopped) {
                    return;
                }
                token = 0;
                // all of them: after that the chat is read for the ones too whose time has not come yet
                var controller = MessagesController.getInstance(account);
                var interested = new ArrayList<Watch>();
                int since = Integer.MAX_VALUE;
                for (var watch : getActive(account)) {
                    if (isAbout(controller, watch, dialogId)) {
                        interested.add(watch);
                        since = Math.min(since, watch.since);
                    }
                }
                if (messages != null) {
                    loaded.addAll(messages);
                    var oldest = messages.isEmpty() ? null : messages.get(messages.size() - 1);
                    if (messages.size() >= PAGE && page + 1 < MAX_PAGES && oldest.messageOwner.date >= since) {
                        load(dialogId, peer, read, oldest.getId(), loaded, page + 1);
                        return;
                    }
                }
                if (!loaded.isEmpty()) {
                    int newest = loaded.get(0).getId();
                    // in the order they were written
                    Collections.reverse(loaded);
                    look(account, interested, dialogId, loaded);
                    if (messages != null) {
                        WatchPosts.setReadId(user, dialogId, newest);
                    }
                }
                AndroidUtilities.runOnUIThread(this::next, PAUSE_MS);
            });
        }

        void stop() {
            stopped = true;
            if (token != 0) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
            }
            WatchPosts.saveRead(user);
        }
    }

    // --- in the background ---

    /** Checks the accounts one after another, after what has come meanwhile is asked from the server. */
    static final class Run {
        private final boolean onlyInstant;
        private final Runnable onDone;
        private final Runnable tick = this::tick;
        private final Runnable keepNetwork = this::keepNetwork;
        private int account = -1;
        private List<Watch> due = new ArrayList<>();
        private int ticks;
        private int settled;
        private boolean asked;
        private Check check;
        private boolean stopped;

        Run(boolean onlyInstant, Runnable onDone) {
            this.onlyInstant = onlyInstant;
            this.onDone = onDone;
        }

        void start() {
            keepNetwork();
            nextAccount();
        }

        private void keepNetwork() {
            for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
                if (UserConfig.getInstance(i).isClientActivated()) {
                    ConnectionsManager.getInstance(i).resumeNetworkMaybe();
                }
            }
            AndroidUtilities.runOnUIThread(keepNetwork, KEEP_NETWORK_MS);
        }

        private void nextAccount() {
            check = null;
            ticks = 0;
            settled = 0;
            asked = false;
            long now = System.currentTimeMillis();
            while (++account < UserConfig.MAX_ACCOUNT_COUNT) {
                due = new ArrayList<>();
                for (var watch : getActive(account)) {
                    // the job can come a bit earlier than the time is over
                    if (watch.isInstant() || !onlyInstant && (watch.checked > now || now - watch.checked >= watch.minutes * MINUTE_MS * 3 / 4)) {
                        due.add(watch);
                    }
                }
                if (!due.isEmpty()) {
                    tick();
                    return;
                }
            }
            // the last account waits for the answers of the model
            waitForModel(0);
        }

        private void waitForModel(int waited) {
            if (stopped) {
                return;
            }
            if (!isChecking() || waited > READY_TICKS * 4) {
                tellUnchecked();
                stopped = true;
                AndroidUtilities.cancelRunOnUIThread(keepNetwork);
                onDone.run();
                return;
            }
            AndroidUtilities.runOnUIThread(() -> waitForModel(waited + 1), TICK_MS);
        }

        private void tick() {
            if (stopped) {
                return;
            }
            var controller = MessagesController.getInstance(account);
            if (!controller.dialogsLoaded && ticks == 0) {
                controller.loadDialogs(0, 0, 500, true);
            }
            int state = ConnectionsManager.getInstance(account).getConnectionState();
            boolean connected = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
            if (connected && !asked) {
                asked = true;
                controller.getDifference();
            } else if (asked) {
                settled = controller.gettingDifference || controller.isGettingChannelDifference() ? 0 : settled + 1;
            }
            if (connected && controller.dialogsLoaded && (settled >= SETTLED_TICKS || ticks > READY_TICKS)) {
                long now = System.currentTimeMillis();
                check = new Check(account, due, () -> {
                    for (var watch : due) {
                        watch.checked = now;
                    }
                    if (!onlyInstant) {
                        saveAll();
                    }
                    nextAccount();
                });
                check.start();
                return;
            }
            if (ticks++ > READY_TICKS) {
                // no connection: the next time
                nextAccount();
                return;
            }
            AndroidUtilities.runOnUIThread(tick, TICK_MS);
        }

        void stop() {
            stopped = true;
            AndroidUtilities.cancelRunOnUIThread(tick);
            AndroidUtilities.cancelRunOnUIThread(keepNetwork);
            if (check != null) {
                check.stop();
            }
        }
    }

    public static class Job extends JobService {
        private Run run;

        @Override
        public boolean onStartJob(JobParameters params) {
            ApplicationLoader.postInitApplication();
            run = new Run(false, () -> {
                run = null;
                jobFinished(params, false);
            });
            run.start();
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            if (run != null) {
                run.stop();
                run = null;
            }
            tellUnchecked();
            // it comes again anyway
            return false;
        }
    }

    // --- the notifications ---

    private static NotificationManager getNotificationManager() {
        return (NotificationManager) ApplicationLoader.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    /** Every subscription has a melody, a vibration and a look of its own, they are in the settings of the system. */
    private static String createChannel(Watch watch) {
        String id = CHANNEL + watch.id;
        if (Build.VERSION.SDK_INT >= 26) {
            var manager = getNotificationManager();
            manager.createNotificationChannelGroup(new NotificationChannelGroup(CHANNEL_GROUP, LocaleController.getString(R.string.AiWatches)));
            // an existing one only gets the new name
            var channel = new NotificationChannel(id, getTitle(watch), NotificationManager.IMPORTANCE_HIGH);
            channel.setGroup(CHANNEL_GROUP);
            channel.enableVibration(true);
            manager.createNotificationChannel(channel);
        }
        return id;
    }

    public static void openSoundSettings(BaseFragment fragment, Watch watch) {
        var context = fragment.getParentActivity();
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= 26) {
                intent = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName())
                        .putExtra(Settings.EXTRA_CHANNEL_ID, createChannel(watch));
            } else {
                intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.getPackageName(), null));
            }
            context.startActivity(intent);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** The system does not stop the connection of the app to save the battery. */
    public static boolean isUnrestricted() {
        var power = (PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
        return power.isIgnoringBatteryOptimizations(ApplicationLoader.applicationContext.getPackageName());
    }

    @SuppressWarnings("BatteryLife")
    public static void askUnrestricted(BaseFragment fragment) {
        var context = fragment.getParentActivity();
        try {
            context.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.getPackageName(), null)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static boolean isOnScreen(int account, long dialogId) {
        return LaunchActivity.isResumed && UserConfig.selectedAccount == account && LaunchActivity.getSafeLastFragment() instanceof ChatActivity chat && chat.getDialogId() == dialogId;
    }

    /** @param posts the oldest first */
    private static void tell(int account, Watch watch, List<WatchPosts.Post> posts) {
        if (find(watch.id) != watch || !watch.on) {
            // it has been deleted or turned off meanwhile
            return;
        }
        WatchPosts.add(watch.id, posts);
        var shown = new ArrayList<WatchPosts.Post>();
        for (var post : posts) {
            if (!isOnScreen(account, post.dialogId())) {
                shown.add(post);
            }
        }
        if (shown.isEmpty()) {
            return;
        }
        try {
            showNotifications(account, watch, shown.subList(Math.max(0, shown.size() - MAX_NOTIFICATIONS), shown.size()));
        } catch (Exception e) {
            // the notifications are not allowed
            FileLog.e(e);
        }
    }

    private static void showNotifications(int account, Watch watch, List<WatchPosts.Post> posts) {
        var context = ApplicationLoader.applicationContext;
        String channel = createChannel(watch);
        String title = getTitle(watch);
        var manager = NotificationManagerCompat.from(context);
        boolean locked = AndroidUtilities.needShowPasscode() || SharedConfig.isWaitingForPasscodeEnter;
        String hiddenText = LocaleController.getString(R.string.AiWatchNewPost);
        for (int i = 0; i < posts.size(); i++) {
            var post = posts.get(i);
            // as with the messages themselves
            boolean hidden = locked || DailyDigest.hidesPreview(account, post.dialogId());
            String text = post.state() == WatchPosts.State.FITS ? post.getShownText() : post.getShownText() + "\n" + LocaleController.getString(R.string.AiWatchUnchecked);
            var builder = new NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.notification)
                    .setColor(NekoConfig.getNotificationColor())
                    .setContentTitle(hidden || post.chat().isEmpty() ? title : title + " · " + post.chat())
                    .setContentText(hidden ? hiddenText : text)
                    .setWhen(post.date() * 1000L)
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_ALL)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setGroup(CHANNEL + watch.id)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    // several at once ring once
                    .setSilent(i < posts.size() - 1)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(new NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.notification).setContentTitle(title).setContentText(hiddenText).build())
                    .setContentIntent(createIntent(context, account, watch, post));
            if (!hidden) {
                builder.setStyle(new NotificationCompat.BigTextStyle().bigText(text));
            }
            manager.notify(TAG + watch.id, getNotificationId(post), builder.build());
        }
        manager.notify(TAG + watch.id, SUMMARY_ID, new NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.notification)
                .setColor(NekoConfig.getNotificationColor())
                .setContentTitle(title)
                .setContentText(hiddenText)
                .setAutoCancel(true)
                .setGroup(CHANNEL + watch.id)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setContentIntent(createIntent(context, account, watch, null))
                .build());
        cancelOldest(watch);
    }

    private static int getNotificationId(WatchPosts.Post post) {
        int id = Long.hashCode(post.dialogId()) * 31 + post.id();
        return id == SUMMARY_ID ? 1 : id;
    }

    private static PendingIntent createIntent(Context context, int account, Watch watch, WatchPosts.Post post) {
        var intent = new Intent(context, LaunchActivity.class)
                .setAction(ACTION_OPEN)
                .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                // otherwise the intents of two posts are the same for the system
                .setData(Uri.parse("watch://" + watch.id + "/" + (post == null ? "" : post.dialogId() + "/" + post.id())))
                .putExtra("currentAccount", account)
                .putExtra(EXTRA_ID, watch.id)
                .putExtra(EXTRA_DIALOG, post == null ? 0 : post.dialogId())
                .putExtra(EXTRA_MESSAGE, post == null ? 0 : post.id());
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static ArrayList<Integer> getShown(Watch watch) {
        var ids = new ArrayList<Integer>();
        var active = getNotificationManager().getActiveNotifications();
        Arrays.sort(active, (a, b) -> Long.compare(a.getNotification().when, b.getNotification().when));
        for (var notification : active) {
            if ((TAG + watch.id).equals(notification.getTag())) {
                ids.add(notification.getId());
            }
        }
        return ids;
    }

    private static void cancelOldest(Watch watch) {
        var shown = getShown(watch);
        shown.remove((Integer) SUMMARY_ID);
        for (int i = 0; i < shown.size() - MAX_NOTIFICATIONS; i++) {
            getNotificationManager().cancel(TAG + watch.id, shown.get(i));
        }
    }

    private static void cancelNotifications(Watch watch) {
        try {
            for (int id : getShown(watch)) {
                getNotificationManager().cancel(TAG + watch.id, id);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // --- on the screen ---

    /** After a tap on the notification; the screen of the app can be still opening. */
    public static void openFromNotification(int account, Intent intent) {
        var watch = find(intent.getIntExtra(EXTRA_ID, 0));
        if (watch == null || getAccount(watch) != account) {
            return;
        }
        long dialogId = intent.getLongExtra(EXTRA_DIALOG, 0);
        int id = intent.getIntExtra(EXTRA_MESSAGE, 0);
        WatchPosts.Post post = null;
        for (var other : WatchPosts.get(watch.id)) {
            if (other.isSame(dialogId, id)) {
                post = other;
            }
        }
        openWhenReady(account, watch, post, OPEN_TRIES);
    }

    private static void openWhenReady(int account, Watch watch, WatchPosts.Post post, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (UserConfig.selectedAccount != account || tries <= 0) {
                return;
            }
            var fragment = LaunchActivity.isResumed ? LaunchActivity.getLastFragmentIncludeMainTabs() : null;
            if (fragment == null || fragment.getParentActivity() == null || fragment.isPaused()) {
                openWhenReady(account, watch, post, tries - 1);
            } else if (post == null) {
                showFound(fragment, watch);
            } else if (!open(fragment, post)) {
                showFound(fragment, watch);
            }
        }, OPEN_DELAY_MS);
    }

    /** @return false if there is no way to the chat */
    private static boolean open(BaseFragment fragment, WatchPosts.Post post) {
        var chat = post.dialogId() < 0 ? fragment.getMessagesController().getChat(-post.dialogId()) : null;
        if (!post.username().isEmpty() && (chat == null || ChatObject.isNotInChat(chat))) {
            Browser.openUrl(fragment.getParentActivity(), "https://t.me/" + post.username() + "/" + post.id());
        } else if (UnreadSummaryHelper.hasProfile(fragment, post.dialogId())) {
            UnreadSummaryHelper.openMessage(fragment, post.dialogId(), post.topicId(), post.id());
        } else {
            return false;
        }
        return true;
    }

    public static int getFoundCount(Watch watch) {
        return (int) WatchPosts.get(watch.id).stream().filter(post -> post.state() != WatchPosts.State.REJECTED).count();
    }

    /** The last posts that the subscription has told about. */
    public static void showFound(BaseFragment fragment, Watch watch) {
        cancelNotifications(watch);
        var sources = new ArrayList<SourcesBottomSheet.Source>();
        for (var post : WatchPosts.get(watch.id)) {
            sources.add(createSource(fragment, post, switch (post.state()) {
                case FITS -> getSure(post);
                case UNCHECKED -> LocaleController.getString(R.string.AiWatchUnchecked);
                case REJECTED -> getRejection(post);
            }));
        }
        if (sources.isEmpty()) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, LocaleController.getString(R.string.AiWatchNothing)).show();
            return;
        }
        fragment.showDialog(new SourcesBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(R.string.AiWatchFound), getTitle(watch), sources, hasProtected(fragment, WatchPosts.get(watch.id))));
    }

    private static String getSure(WatchPosts.Post post) {
        return post.percent() == WatchPosts.Post.UNKNOWN ? "" : LocaleController.formatString(R.string.AiWatchSureShown, post.percent());
    }

    private static String getRejection(WatchPosts.Post post) {
        String sure = getSure(post);
        return LocaleController.getString(R.string.AiWatchByModel) + (sure.isEmpty() ? "" : " · " + sure);
    }

    /** The text of such a chat must not be copied, also from the screen. */
    private static boolean hasProtected(BaseFragment fragment, List<WatchPosts.Post> posts) {
        for (var post : posts) {
            if (post.dialogId() < 0 && fragment.getMessagesController().isChatNoForwards(-post.dialogId())) {
                return true;
            }
        }
        return false;
    }

    /** @param note why it does not count, or empty */
    private static SourcesBottomSheet.Source createSource(BaseFragment fragment, WatchPosts.Post post, String note) {
        String text = note.isEmpty() ? post.getShownText() : note + "\n" + post.getShownText();
        return new SourcesBottomSheet.Source(post.chat(), 0, LocaleController.formatDateAudio(post.date(), true), text, () -> open(fragment, post));
    }

    // --- a try on old messages ---

    /** @param posts what would have been found, the newest first */
    public interface TestCallback {
        void onProgress(int chats, int total);

        void onDone();

        void onFailed();
    }

    private record Rejected(WatchPosts.Post post, String reason) {
    }

    /** Looks for the words in what the chats have now, and shows what it finds together with what it leaves out. */
    public static final class Test {
        private final BaseFragment fragment;
        private final int account;
        private final Watch watch;
        private final TestCallback callback;
        private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
        private final LinkedHashMap<String, WatchPosts.Post> found = new LinkedHashMap<>();
        private final LinkedHashMap<String, Rejected> rejected = new LinkedHashMap<>();
        private final HashSet<String> messages = new HashSet<>();
        private int token;
        private AiClient.Task task;
        private int total;
        // chats and searches that Telegram has not answered
        private int failed;
        private boolean answered;
        private boolean stopped;

        public Test(BaseFragment fragment, Watch watch, TestCallback callback) {
            this.fragment = fragment;
            this.account = fragment.getCurrentAccount();
            this.watch = watch;
            this.callback = callback;
            watch.onRulesChanged();
        }

        public void start() {
            var controller = MessagesController.getInstance(account);
            for (var channel : watch.channels) {
                addChat(channel.getDialogId(), getPeer(channel));
            }
            var dialogs = new ArrayList<>(controller.getAllDialogs());
            Collections.sort(dialogs, (a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
            for (var dialog : dialogs) {
                if (steps.size() < TEST_CHATS + watch.channels.size() && watch.findChannel(dialog.id) == null && isAbout(controller, watch, dialog.id)) {
                    addChat(dialog.id, controller.getInputPeer(dialog.id));
                }
            }
            if ((watch.own == Watch.OWN_ALL || watch.own == Watch.OWN_CHANNELS) && !watch.words.isEmpty()) {
                // the other chats too; the server finds only the same form of a word
                var words = watch.words.get(0);
                for (int i = 0; i < Math.min(TEST_SEARCHES, words.size()); i++) {
                    addSearch(words.get(i).replaceAll("[*\"]", " ").trim());
                }
            }
            total = steps.size();
            next();
        }

        private void addChat(long dialogId, TLRPC.InputPeer peer) {
            steps.add(() -> token = loadHistory(account, peer, 0, 0, loaded -> {
                token = 0;
                if (loaded != null) {
                    add(loaded);
                } else {
                    failed++;
                }
                next();
            }));
        }

        private void addSearch(String words) {
            steps.add(() -> {
                var request = new TLRPC.TL_messages_searchGlobal();
                request.broadcasts_only = watch.own == Watch.OWN_CHANNELS;
                request.q = words;
                request.filter = new TLRPC.TL_inputMessagesFilterEmpty();
                request.offset_peer = new TLRPC.TL_inputPeerEmpty();
                request.limit = TEST_FOUND;
                token = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    token = 0;
                    if (!stopped && response instanceof TLRPC.messages_Messages result) {
                        add(read(account, result));
                    } else {
                        failed++;
                    }
                    next();
                }));
            });
        }

        private void next() {
            if (stopped) {
                return;
            }
            callback.onProgress(total - steps.size(), total);
            var step = steps.poll();
            if (step != null) {
                step.run();
            } else {
                check();
            }
        }

        private void add(List<MessageObject> loaded) {
            answered = true;
            var controller = MessagesController.getInstance(account);
            for (var message : loaded) {
                long dialogId = message.getDialogId();
                String key = dialogId + "_" + message.getId();
                if (message.isOut() || !isAbout(controller, watch, dialogId) || !isInTopic(account, watch, dialogId, message) || !messages.add(key)) {
                    continue;
                }
                String text = getText(message);
                String file = getFile(message);
                var match = watch.match(text, file, watch.local.contains(dialogId));
                if (match.isFound() || match.isRejected()) {
                    var post = createPost(account, watch, dialogId, message, text, file, match.words());
                    if (match.isFound()) {
                        found.put(key, post);
                    } else {
                        rejected.put(key, new Rejected(post, switch (match.verdict()) {
                            case EXCLUDED -> LocaleController.formatString(R.string.AiWatchExcluded, match.words());
                            case OTHER_PLACE -> LocaleController.formatString(R.string.AiWatchOtherPlace, match.words());
                            default -> LocaleController.getString(R.string.AiWatchNoPlace);
                        }));
                    }
                }
            }
        }

        private void check() {
            if (!answered) {
                stopped = true;
                callback.onFailed();
                return;
            }
            var posts = getNewest(found.values(), watch.ai ? MAX_CHECKED : TEST_FOUND);
            if (watch.ai) {
                check(posts, new ArrayList<>());
            } else {
                show(posts);
            }
        }

        /** The posts of private chats can have another model than those of channels: each one gets only its own. */
        private void check(List<WatchPosts.Post> left, List<WatchPosts.Post> checked) {
            if (left.isEmpty()) {
                show(getNewest(checked, checked.size()));
                return;
            }
            var target = getTarget(account, watch, left.get(0).dialogId());
            var posts = new ArrayList<WatchPosts.Post>();
            var others = new ArrayList<WatchPosts.Post>();
            for (var post : left) {
                var own = getTarget(account, watch, post.dialogId());
                (Objects.equals(own == null ? null : own.chats + own.key, target == null ? null : target.chats + target.key) ? posts : others).add(post);
            }
            task = Watcher.check(watch, target, posts, true, result -> {
                task = null;
                if (!stopped) {
                    checked.addAll(result);
                    check(others, checked);
                }
            });
        }

        private static List<WatchPosts.Post> getNewest(Collection<WatchPosts.Post> posts, int max) {
            var sorted = new ArrayList<>(posts);
            sorted.sort((a, b) -> Integer.compare(b.date(), a.date()));
            return new ArrayList<>(sorted.subList(0, Math.min(max, sorted.size())));
        }

        /** @param checked the ones that were given to the model, or all of them */
        private void show(List<WatchPosts.Post> checked) {
            stopped = true;
            callback.onDone();
            if (fragment.getParentActivity() == null || fragment.isPaused()) {
                return;
            }
            var sources = new ArrayList<SourcesBottomSheet.Source>();
            var fitting = getFitting(checked);
            for (var post : fitting) {
                String sure = getSure(post);
                sources.add(createSource(fragment, post, LocaleController.formatString(R.string.AiWatchHit, post.words()) + (sure.isEmpty() ? "" : " · " + sure)
                        + (post.state() == WatchPosts.State.FITS ? "" : "\n" + LocaleController.getString(R.string.AiWatchUnchecked))));
            }
            for (var post : checked) {
                if (post.state() == WatchPosts.State.REJECTED) {
                    sources.add(createSource(fragment, post, getRejection(post)));
                }
            }
            var others = new ArrayList<>(rejected.values());
            others.sort((a, b) -> Integer.compare(b.post.date(), a.post.date()));
            for (var other : others.subList(0, Math.min(TEST_REJECTED, others.size()))) {
                sources.add(createSource(fragment, other.post, other.reason));
            }
            String result = LocaleController.formatString(R.string.AiWatchTested, messages.size(), fitting.size())
                    + (failed == 0 ? "" : ". " + LocaleController.formatString(R.string.AiWatchTestUnread, failed, total));
            if (sources.isEmpty()) {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, result).show();
                return;
            }
            fragment.showDialog(new SourcesBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(R.string.AiWatchTest), result, sources, hasProtected(fragment, checked)));
        }

        public void stop() {
            stopped = true;
            if (token != 0) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
            }
            if (task != null) {
                task.cancel();
            }
        }
    }
}

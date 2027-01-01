package tw.nekomimi.nekogram.summary;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TimeZone;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.helpers.PasscodeHelper;

/**
 * Once a day the unread messages of the chosen chats are summarized while the app is closed, and a notification tells
 * it; the summary can also be posted to a chat. There can be several digests, see {@link Digest}. The alarm is not
 * exact, so that no permission is needed; the work itself is a job that waits for the network.
 */
public final class DailyDigest {

    public static final String ACTION_OPEN = "com.tmessages.opendigest";
    /** Which digest the notification is about. */
    public static final String EXTRA_ID = "digest";

    private static final String ACTION_ALARM = "tw.nekomimi.nekogram.DIGEST";
    private static final String CHANNEL = "ai_digest";
    private static final int ALARM_ID = 73150;
    // of the job and of the notification, together with the id of the digest
    private static final int BASE_ID = 73200;
    // the user has asked for it now
    private static final String EXTRA_NOW = "now";
    // how many times the system has stopped it
    private static final String EXTRA_TRIES = "tries";
    private static final int MAX_TRIES = 2;
    // of a notification: there is no digest behind it yet
    private static final String EXTRA_MISSING = "missing";
    private static final int MAX_NOTIFICATION_CHARS = 1500;
    // the system does not take a shorter one
    private static final long WINDOW_MS = 10 * 60 * 1000L;

    // the list of chats comes from the database, the news about it from the server
    private static final int LOAD_DIALOGS = 500;
    private static final int TICK_MS = 500;
    private static final int READY_TICKS = 120;
    private static final int DETAILS_TICKS = 20;
    // the counters come after the answer of the server, one chat after another
    private static final int SETTLED_TICKS = 5;
    // more chats than a digest takes
    private static final int MAX_USERS = 60;
    // the connection goes to sleep in the background
    private static final int RESUME_TICKS = 20;

    private static final int OPEN_TRIES = 60;
    private static final int OPEN_DELAY_MS = 200;

    // one after another: the model on the phone answers only one question at a time
    private static final ArrayList<Run> runs = new ArrayList<>();

    // what the list was read from
    private static String stored;
    private static ArrayList<Digest> digests = new ArrayList<>();

    private DailyDigest() {
    }

    // --- settings ---

    private static synchronized ArrayList<Digest> getAll() {
        if (!NekoConfig.aiDigests.equals(stored)) {
            stored = NekoConfig.aiDigests;
            digests = Digest.read(stored);
        }
        return digests;
    }

    private static synchronized void saveAll() {
        stored = Digest.write(digests);
        NekoConfig.setAiDigests(stored);
    }

    /** The digests of this account. */
    public static ArrayList<Digest> getDigests(int account) {
        long user = UserConfig.getInstance(account).getClientUserId();
        var result = new ArrayList<Digest>();
        for (var digest : getAll()) {
            if (digest.user == user) {
                result.add(digest);
            }
        }
        return result;
    }

    /** Null if it has been deleted. */
    public static Digest find(int id) {
        for (var digest : getAll()) {
            if (digest.id == id) {
                return digest;
            }
        }
        return null;
    }

    /** A new one, in the list after the first {@link #save}. */
    public static Digest create(int account) {
        return new Digest(Digest.nextId(getAll()), UserConfig.getInstance(account).getClientUserId());
    }

    /** After a change of its settings. */
    public static void save(Digest digest) {
        if (find(digest.id) == null) {
            getAll().add(digest);
        }
        saveAll();
        schedule();
    }

    /** A new one about what the user has just looked for, not saved yet. */
    static Digest createAbout(int account, String query) {
        var digest = create(account);
        digest.setQuery(query);
        digest.setName(digest.query);
        return digest;
    }

    /** The first one after a change of the time comes at the next hour and not at once. */
    public static void restart(Digest digest) {
        digest.last = System.currentTimeMillis();
        save(digest);
    }

    public static void turnOff(Digest digest) {
        digest.on = false;
        save(digest);
        cancelJob(digest);
        UnreadSummaryHelper.forgetDigest(digest);
    }

    public static void delete(Digest digest) {
        getAll().remove(digest);
        saveAll();
        schedule();
        cancelJob(digest);
        UnreadSummaryHelper.forgetDigest(digest);
        NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(BASE_ID + digest.id);
    }

    /** The account of the digest, -1 if the user has left it. */
    static int getAccount(Digest digest) {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            var config = UserConfig.getInstance(account);
            if (config.isClientActivated() && config.getClientUserId() == digest.user) {
                return account;
            }
        }
        return -1;
    }

    public static String getTitle(Digest digest) {
        return digest.name.isEmpty() ? LocaleController.getString(R.string.AiDigest) : digest.name;
    }

    /** A digest is not made of digests. */
    static boolean hasPosts(int account, long dialogId) {
        for (var digest : getDigests(account)) {
            if (digest.postTo == dialogId) {
                return true;
            }
        }
        return false;
    }

    /** Why the digest cannot be posted to this chat, null if it can. */
    public static String getPostProblem(int account, long dialogId) {
        return DigestSender.getProblem(account, dialogId);
    }

    /** The digest among the other summaries, see {@link UnreadSummaryHelper#openDialogs}. */
    static String getList(Digest digest) {
        return "digest" + digest.id + (digest.id == Digest.ONCE ? "|" + digest.query + "|" + (digest.period == null ? "" : digest.period.write()) + (digest.timed ? "|timed" : "") : "");
    }

    /** All the chosen folders have been deleted: other chats must not get into the digest instead. */
    private static boolean areFoldersGone(int account, Digest digest) {
        if (digest.folders.isEmpty() || !digest.chats.isEmpty()) {
            return false;
        }
        for (var filter : MessagesController.getInstance(account).dialogFilters) {
            if (digest.folders.contains(filter.id)) {
                return false;
            }
        }
        return true;
    }

    /** The user of the digests leaves: nothing about the chats stays on the phone. */
    public static void onLogout(int account) {
        long user = UserConfig.getInstance(account).getClientUserId();
        AndroidUtilities.runOnUIThread(() -> {
            // the user is not known any more if another device has ended the session
            AiTabs.close(window -> window.account == account);
            UnreadSummaryHelper.forgetUser(user);
            MessageExplainer.forgetUser(user);
            NekoConfig.setAiSummaryChats(user, Collections.emptySet());
            NekoConfig.setAiSearchGroups(user, null);
            for (var digest : new ArrayList<>(getAll())) {
                if (digest.user == user) {
                    delete(digest);
                }
            }
        });
    }

    /** The models that get the chats; a digest can have all the types of them, and the found posts are only of channels. */
    public static ArrayList<AiClient.Target> getTargets(Digest digest) {
        return digest.isSearch() ? getTargets(NekoConfig.AI_CHATS_CHANNELS) : getTargets();
    }

    /** The models on the phone go through the chats one by one. */
    public static boolean canGoByTopics(List<AiClient.Target> targets) {
        for (var target : targets) {
            if (!target.isDevice) {
                return true;
            }
        }
        return false;
    }

    public static ArrayList<AiClient.Target> getTargets() {
        return getTargets(NekoConfig.AI_CHATS_PRIVATE, NekoConfig.AI_CHATS_GROUPS, NekoConfig.AI_CHATS_CHANNELS);
    }

    private static ArrayList<AiClient.Target> getTargets(int... types) {
        var targets = new ArrayList<AiClient.Target>();
        var seen = new HashSet<String>();
        for (int chats : types) {
            var target = AiClient.getTarget(chats);
            // the same model with other fast decisions is another receiver
            if (seen.add(target.key + "|" + (Decisions.isAllowed(target, 0) ? Decisions.getTitle(target) : ""))) {
                targets.add(target);
            }
        }
        return targets;
    }

    /** AICore answers only the app on the screen. The downloaded model does it instead, also on the phone. Null if there is none. */
    public static AiClient.Target getBackgroundTarget(AiClient.Target target) {
        return target.provider == NekoConfig.AI_PROVIDER_AICORE ? AiClient.getUnfilteredDeviceTarget(target.chats) : target;
    }

    // --- the time ---

    /** Also after every start of the app: a stopped app loses its alarms. */
    public static synchronized void schedule() {
        long now = System.currentTimeMillis();
        long time = Long.MAX_VALUE;
        boolean changed = false;
        for (var digest : getAll()) {
            if (digest.last > now) {
                // the clock was set back
                digest.last = now;
                changed = true;
            }
            if (digest.on && getAccount(digest) >= 0) {
                time = Math.min(time, DigestTime.next(now, digest.minutes, digest.last, TimeZone.getDefault()));
            }
        }
        if (changed) {
            saveAll();
        }
        var context = ApplicationLoader.applicationContext;
        try {
            var alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            var intent = createAlarm(context, ALARM_ID);
            var soon = createAlarm(context, ALARM_ID + 1);
            alarms.cancel(intent);
            alarms.cancel(soon);
            if (time != Long.MAX_VALUE) {
                if (Build.VERSION.SDK_INT < 31) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent);
                } else {
                    // exact ones need a permission. The first alarm can come an hour late, but also while the phone
                    // sleeps; the second one comes soon if it does not sleep. The later of them finds nothing to do.
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent);
                    alarms.setWindow(AlarmManager.RTC_WAKEUP, time, WINDOW_MS, soon);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static PendingIntent createAlarm(Context context, int id) {
        return PendingIntent.getBroadcast(context, id, new Intent(context, Receiver.class).setAction(ACTION_ALARM), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** The accounts are known. */
    public static void onAppStart() {
        schedule();
        UnreadSummaryHelper.cleanSavedDigests();
    }

    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            // the accounts are not known before that, for example after a restart of the phone
            ApplicationLoader.postInitApplication();
            long now = System.currentTimeMillis();
            var due = new ArrayList<Digest>();
            // otherwise the phone was started, its clock was changed or the app was updated
            if (ACTION_ALARM.equals(intent.getAction())) {
                for (var digest : getAll()) {
                    if (digest.on && DigestTime.isDue(now, digest.minutes, digest.last, TimeZone.getDefault())) {
                        digest.last = now;
                        due.add(digest);
                    }
                }
            }
            if (!due.isEmpty()) {
                saveAll();
            }
            schedule();
            for (var digest : due) {
                if (findRun(digest.id) == null) {
                    startJob(context, digest, false, 0);
                }
            }
        }
    }

    /** At once, whatever the time is. A notification tells about the end. */
    public static void makeNow(Digest digest) {
        if (findRun(digest.id) != null) {
            return;
        }
        long time = System.currentTimeMillis();
        if (digest.on && DigestTime.isDue(time, digest.minutes, digest.last, TimeZone.getDefault())) {
            // the alarm is only late
            digest.last = time;
            saveAll();
            schedule();
        }
        startJob(ApplicationLoader.applicationContext, digest, true, 0);
    }

    private static void cancelJob(Digest digest) {
        stopRun(digest);
        // it can still be waiting for the network
        ((JobScheduler) ApplicationLoader.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(BASE_ID + digest.id);
    }

    private static JobInfo.Builder createJob(Context context, Digest digest, boolean now, int tries) {
        var extras = new PersistableBundle();
        extras.putInt(EXTRA_NOW, now ? 1 : 0);
        extras.putInt(EXTRA_TRIES, tries);
        // it can wait for the network longer than the phone is on
        return new JobInfo.Builder(BASE_ID + digest.id, new ComponentName(context, Service.class)).setExtras(extras).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true);
    }

    private static void startJob(Context context, Digest digest, boolean now, int tries) {
        if (digest.posting) {
            digest.posting = false;
            saveAll();
        }
        var scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        try {
            // at once and with the network, also while the phone sleeps; the system limits the time of such jobs
            if (Build.VERSION.SDK_INT >= 31 && scheduler.schedule(createJob(context, digest, now, tries).setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS) {
                return;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        scheduler.schedule(createJob(context, digest, now, tries).build());
    }

    public static class Service extends JobService {
        @Override
        public boolean onStartJob(JobParameters params) {
            ApplicationLoader.postInitApplication();
            var digest = find(params.getJobId() - BASE_ID);
            int account = digest == null ? -1 : getAccount(digest);
            // a hidden account must not show itself, as with the messages
            if (account < 0 || PasscodeHelper.isAccountHidden(account)) {
                return false;
            }
            boolean now = params.getExtras().getInt(EXTRA_NOW) != 0;
            if (!digest.on && !now) {
                return false;
            }
            if (digest.posting) {
                // the app was stopped while the post was on its way, and the system repeats the job
                digest.posting = false;
                saveAll();
                DailyDigest.notify(account, digest, LocaleController.getString(R.string.AiDigestReady), false, false);
                return false;
            }
            runs.add(new Run(account, digest, now, () -> jobFinished(params, false)));
            startNext();
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            // no time or no network any more
            var run = findRun(params.getJobId() - BASE_ID);
            if (run == null) {
                return false;
            }
            int tries = params.getExtras().getInt(EXTRA_TRIES) + 1;
            run.stop();
            if (run.onSent != null) {
                run.onSent.run();
            } else if (tries < MAX_TRIES) {
                startJob(this, run.digest, run.now, tries);
            } else {
                notifyFailed(run.account, run.digest, null);
            }
            return false;
        }
    }

    // --- the work ---

    private static Run findRun(int id) {
        for (var run : runs) {
            if (run.digest.id == id) {
                return run;
            }
        }
        return null;
    }

    private static void stopRun(Digest digest) {
        var run = findRun(digest.id);
        if (run != null) {
            run.finish();
        }
    }

    private static void startNext() {
        if (!runs.isEmpty() && !runs.get(0).started) {
            runs.get(0).start();
        }
    }

    /** Waits for the chats, summarizes them, posts the summary and shows the notification. UI thread. */
    private static class Run {
        final int account;
        final Digest digest;
        final boolean now;
        boolean started;
        // the post is on its way: it arrives even if nobody waits for it
        Runnable onSent;
        // the user can change the digest meanwhile
        private Digest task;
        private final MessagesController controller;
        private final Runnable onDone;
        private final Runnable tick = this::tick;
        private int ticks;
        private int detailsTicks;
        private boolean asked;
        private int settledTicks;
        private int unread;
        private Runnable cancel;

        Run(int account, Digest digest, boolean now, Runnable onDone) {
            this.account = account;
            this.digest = digest;
            this.now = now;
            this.controller = MessagesController.getInstance(account);
            this.onDone = onDone;
        }

        void start() {
            started = true;
            // after a failure the notification is about a new one
            UnreadSummaryHelper.forgetDigest(digest);
            digest.posted = 0;
            saveAll();
            task = digest.copy();
            loadDialogs(account);
            tick();
        }

        /** The caller finishes the job. */
        void stop() {
            AndroidUtilities.cancelRunOnUIThread(tick);
            if (cancel != null) {
                cancel.run();
                cancel = null;
            }
            runs.remove(this);
            startNext();
        }

        private void finish() {
            if (runs.contains(this)) {
                stop();
                onDone.run();
            }
        }

        private void tick() {
            if (!runs.contains(this)) {
                return;
            }
            if (ticks++ % RESUME_TICKS == 0) {
                ConnectionsManager.getInstance(account).resumeNetworkMaybe();
            }
            if (cancel == null) {
                // after a minute what is known by then has to do
                if (isLoaded(account) && (isSynced() && (hasDetails() || detailsTicks++ >= DETAILS_TICKS) || asked && ticks > READY_TICKS)) {
                    summarize();
                } else if (ticks > READY_TICKS) {
                    notifyFailed(account, digest, LocaleController.getString(R.string.AiDigestNoConnection));
                    finish();
                    return;
                }
            }
            AndroidUtilities.runOnUIThread(tick, TICK_MS);
        }

        /** The app has slept: what came meanwhile is asked from the server first. */
        private boolean isSynced() {
            int state = ConnectionsManager.getInstance(account).getConnectionState();
            if (state != ConnectionsManager.ConnectionStateConnected && state != ConnectionsManager.ConnectionStateUpdating) {
                return false;
            }
            if (!asked) {
                asked = true;
                controller.getDifference();
                return false;
            }
            if (task.isSearch()) {
                // the server finds the posts
                return true;
            }
            int now = 0;
            for (var dialog : getDialogs(account, task)) {
                now += dialog.unread_count;
            }
            boolean changing = controller.gettingDifference || controller.isGettingChannelDifference() || now != unread;
            unread = now;
            settledTicks = changing ? 0 : settledTicks + 1;
            return settledTicks >= SETTLED_TICKS;
        }

        /** 0 for the unread messages */
        private int getSince() {
            return task.period == null ? 0 : task.period.getStart(ConnectionsManager.getInstance(account).getCurrentTime()) - getDelay();
        }

        /** In seconds, see {@link DigestTime#getDelay}. */
        private int getDelay() {
            return now ? 0 : (int) (DigestTime.getDelay(System.currentTimeMillis(), task.minutes, TimeZone.getDefault()) / 1000);
        }

        private static boolean isDue(TLRPC.Dialog dialog, int since) {
            return since == 0 ? dialog.unread_count > 0 : dialog.last_message_date >= since;
        }

        /** The unread messages of a forum are counted by its topics, and whether a private chat may be copied is not in the list of chats. */
        private boolean hasDetails() {
            if (task.isSearch()) {
                return true;
            }
            boolean all = true;
            int users = 0;
            int since = getSince();
            for (var dialog : getDialogs(account, task)) {
                if (!isDue(dialog, since)) {
                    continue;
                }
                if (dialog.id > 0) {
                    if (task.isPosted() && controller.getUserFull(dialog.id) == null && ++users <= MAX_USERS) {
                        all = false;
                        if (detailsTicks == 0) {
                            controller.loadFullUser(controller.getUser(dialog.id), 0, true);
                        }
                    }
                    continue;
                }
                if (!ChatObject.isForum(controller.getChat(-dialog.id))) {
                    continue;
                }
                var topics = controller.getTopicsController().getTopics(-dialog.id);
                if (topics == null || topics.isEmpty()) {
                    all = false;
                    if (detailsTicks == 0) {
                        controller.getTopicsController().preloadTopics(-dialog.id);
                    }
                }
            }
            return all;
        }

        private void summarize() {
            // it can be done, or fail, before it returns
            cancel = () -> {
            };
            if (areFoldersGone(account, task)) {
                DailyDigest.notify(account, digest, LocaleController.getString(R.string.AiDigestFoldersGone), false, false);
                finish();
                return;
            }
            var started = UnreadSummaryHelper.summarizeInBackground(account, task, getDialogs(account, task), now && LaunchActivity.isResumed, getDelay(), (text, error, hidden, post) -> {
                if (error != null) {
                    notifyFailed(account, digest, error);
                } else if (text != null && post != null) {
                    post(text, hidden, post);
                    return;
                } else if (text != null) {
                    notifyDone(account, digest, text, hidden);
                } else if (now) {
                    // the user waits for an answer
                    DailyDigest.notify(account, digest, LocaleController.getString(hasOnlyMuted() ? R.string.AiSummaryOnlyMuted : !task.query.isEmpty() ? R.string.AiAskNotFoundChat : task.period != null ? R.string.AiPeriodNothing : R.string.AiSummaryNoUnread), false, false);
                }
                finish();
            });
            if (cancel != null) {
                cancel = started;
            }
        }

        /** There are messages for it, and they are left out. */
        private boolean hasOnlyMuted() {
            if (NekoConfig.aiSummarySkipMuted && task.isAboutAll() && !task.isSearch()) {
                int since = getSince();
                for (var dialog : getDialogs(account, task)) {
                    if (isDue(dialog, since) && MessagesController.getInstance(account).isDialogMuted(dialog.id, 0)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private void post(String text, boolean hidden, DigestPost post) {
            var reached = digest.getReached();
            digest.addReached(post.reached);
            digest.posting = true;
            saveAll();
            onSent = () -> {
                digest.posting = false;
                saveAll();
                notifyDone(account, digest, text, hidden);
            };
            var sender = new DigestSender(account, task.postTo, task.postTopic, post, (messageId, error) -> {
                boolean same = digest.postTo == task.postTo && digest.postTopic == task.postTopic;
                if (error != null) {
                    if (same) {
                        digest.setReached(reached);
                    }
                    digest.posting = false;
                    saveAll();
                    // the summary itself is there
                    DailyDigest.notify(account, digest, error + "\n\n" + text, true, hidden);
                } else {
                    digest.posted = same ? messageId : 0;
                    onSent.run();
                }
                finish();
            });
            cancel = sender::cancel;
            sender.start();
        }
    }

    private static boolean isLoaded(int account) {
        var controller = MessagesController.getInstance(account);
        return controller.dialogsLoaded && controller.dialogFiltersLoaded;
    }

    private static void loadDialogs(int account) {
        if (!isLoaded(account)) {
            MessagesController.getInstance(account).loadDialogs(0, 0, LOAD_DIALOGS, true);
        }
    }

    /** The chosen chats together with the ones of the chosen folders. */
    private static ArrayList<TLRPC.Dialog> getDialogs(int account, Digest digest) {
        var controller = MessagesController.getInstance(account);
        if (digest.isAboutAll()) {
            // without the archive, as in the list of all the chats
            return new ArrayList<>(controller.getDialogs(0));
        }
        var dialogs = new LinkedHashSet<TLRPC.Dialog>();
        for (long id : digest.chats) {
            // the chats that are not loaded have been quiet for long
            var dialog = controller.dialogs_dict.get(id);
            if (dialog != null) {
                dialogs.add(dialog);
            }
        }
        for (var filter : controller.dialogFilters) {
            if (filter.isDefault() || !digest.folders.contains(filter.id)) {
                continue;
            }
            for (var dialog : controller.getAllDialogs()) {
                if (filter.includesDialog(AccountInstance.getInstance(account), dialog.id, dialog)) {
                    dialogs.add(dialog);
                }
            }
        }
        var sorted = new ArrayList<>(dialogs);
        Collections.sort(sorted, (a, b) -> Integer.compare(b.last_message_date, a.last_message_date));
        return sorted;
    }

    // --- the notification ---

    private static void notifyDone(int account, Digest digest, String text, boolean hidden) {
        notify(account, digest, text.length() > MAX_NOTIFICATION_CHARS ? text.substring(0, MAX_NOTIFICATION_CHARS) + "…" : text, true, hidden);
    }

    /** The notifications about new messages of this chat do not show their text. */
    static boolean hidesPreview(int account, long dialogId) {
        var preferences = MessagesController.getNotificationsSettings(account);
        String key = dialogId > 0 ? "EnablePreviewAll" : ChatObject.isChannelAndNotMegaGroup(MessagesController.getInstance(account).getChat(-dialogId)) ? "EnablePreviewChannel" : "EnablePreviewGroup";
        return !preferences.getBoolean("content_preview_" + dialogId, true) || !preferences.getBoolean(key, true);
    }

    /** @param reason null if the system has stopped it */
    private static void notifyFailed(int account, Digest digest, String reason) {
        String text = LocaleController.getString(R.string.AiDigestTap);
        notify(account, digest, TextUtils.isEmpty(reason) ? text : reason + "\n" + text, false, false, true);
    }

    private static void notify(int account, Digest digest, String text, boolean isPrivate, boolean isHidden) {
        notify(account, digest, text, isPrivate, isHidden, false);
    }

    /** @param isMissing a tap makes the digest */
    private static void notify(int account, Digest digest, String text, boolean isPrivate, boolean isHidden, boolean isMissing) {
        var context = ApplicationLoader.applicationContext;
        try {
            int id = BASE_ID + digest.id;
            if (Build.VERSION.SDK_INT >= 26) {
                var channel = new NotificationChannel(CHANNEL, LocaleController.getString(R.string.AiDigest), NotificationManager.IMPORTANCE_DEFAULT);
                ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(channel);
            }
            var intent = new Intent(context, LaunchActivity.class)
                    .setAction(ACTION_OPEN)
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("currentAccount", account)
                    .putExtra(EXTRA_ID, digest.id)
                    .putExtra(EXTRA_MISSING, isMissing);
            String ready = LocaleController.getString(R.string.AiDigestReady);
            // as with the messages themselves
            boolean hidden = isHidden || isPrivate && (AndroidUtilities.needShowPasscode() || SharedConfig.isWaitingForPasscodeEnter);
            var builder = new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(hidden ? getPublicTitle(digest) : getTitle(digest))
                    .setContentText(hidden ? ready : text)
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setContentIntent(PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            if (!hidden) {
                builder.setStyle(new NotificationCompat.BigTextStyle().bigText(text));
            }
            if (isPrivate) {
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(createPublic(context, getPublicTitle(digest), ready));
            }
            NotificationManagerCompat.from(context).notify(id, builder.build());
        } catch (Exception e) {
            // the notifications are not allowed
            FileLog.e(e);
        }
    }

    /** What the user asks about is not for everybody who sees the phone. */
    private static String getPublicTitle(Digest digest) {
        return digest.query.isEmpty() ? getTitle(digest) : LocaleController.getString(R.string.AiDigest);
    }

    private static Notification createPublic(Context context, String title, String text) {
        return new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(title)
                .setContentText(text)
                .build();
    }

    // --- on the screen ---

    /** The last digest, or a new one if there is none from the last day. */
    public static void open(BaseFragment fragment, Digest digest) {
        int account = fragment.getCurrentAccount();
        if (!isLoaded(account)) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, LocaleController.getString(R.string.Loading)).show();
        }
        whenLoaded(account, () -> show(fragment, digest), OPEN_TRIES);
    }

    /** After a tap on the notification; the screen of the app can be still opening. */
    public static void openFromNotification(int account, Intent intent) {
        var digest = find(intent.getIntExtra(EXTRA_ID, 0));
        if (digest != null) {
            loadDialogs(account);
            openFromNotification(account, digest, intent.getBooleanExtra(EXTRA_MISSING, false), OPEN_TRIES);
        }
    }

    private static void openFromNotification(int account, Digest digest, boolean isMissing, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (UserConfig.selectedAccount != account || tries <= 0) {
                return;
            }
            var fragment = LaunchActivity.isResumed ? LaunchActivity.getLastFragmentIncludeMainTabs() : null;
            if (fragment == null || fragment.getParentActivity() == null || fragment.isPaused() || !isLoaded(account)) {
                openFromNotification(account, digest, isMissing, tries - 1);
                return;
            }
            if (isMissing && digest.isPosted()) {
                // it belongs to the chat and not only to a window
                makeNow(digest);
                showMaking(fragment);
            } else if (!openPost(fragment, digest) && !show(fragment, digest)) {
                openFromNotification(account, digest, isMissing, tries - 1);
            }
        }, OPEN_DELAY_MS);
    }

    public static void showMaking(BaseFragment fragment) {
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, LocaleController.getString(R.string.AiDigestMaking)).show();
    }

    private static boolean openPost(BaseFragment fragment, Digest digest) {
        if (digest.posted == 0 || digest.postTo == 0) {
            return false;
        }
        UnreadSummaryHelper.openMessage(fragment, digest.postTo, digest.postTopic, digest.posted);
        return true;
    }

    private static void whenLoaded(int account, Runnable action, int tries) {
        if (isLoaded(account)) {
            action.run();
        } else if (tries > 0) {
            loadDialogs(account);
            AndroidUtilities.runOnUIThread(() -> whenLoaded(account, action, tries - 1), OPEN_DELAY_MS);
        }
    }

    /** @return false if the screen cannot show it yet */
    private static boolean show(BaseFragment fragment, Digest digest) {
        int account = fragment.getCurrentAccount();
        if (areFoldersGone(account, digest)) {
            BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.AiDigestFoldersGone)).show();
            return true;
        }
        if (digest.isPosted() && findRun(digest.id) != null) {
            showMaking(fragment);
            return true;
        }
        // the user does not wait for the notification
        stopRun(digest);
        UnreadSummaryHelper.loadSavedDigest(account, digest);
        return UnreadSummaryHelper.openDialogs(fragment, getList(digest), new UnreadSummaryHelper.Starter() {
            @Override
            public void start(BaseFragment on, int afterId, boolean again, Period period) {
                UnreadSummaryHelper.summarizeDialogs(on, digest, getDialogs(account, digest), period, this, again);
            }
        });
    }
}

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
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.TimeZone;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.helpers.PasscodeHelper;

/**
 * Once a day the unread messages of the chosen folders are summarized while the app is closed, and a notification
 * tells it. The alarm is not exact, so that no permission is needed; the work itself is a job that waits for the network.
 */
public final class DailyDigest {

    public static final String ACTION_OPEN = "com.tmessages.opendigest";
    /** The digest among the other summaries, see {@link UnreadSummaryHelper#openDialogs}. */
    static final String LIST = "digest";

    private static final String ACTION_ALARM = "tw.nekomimi.nekogram.DIGEST";
    private static final String CHANNEL = "ai_digest";
    // of the job and of the notification
    private static final int ID = 73150;
    private static final int MAX_NOTIFICATION_CHARS = 1500;
    // the system does not take a shorter one
    private static final long WINDOW_MS = 10 * 60 * 1000L;

    // the list of chats comes from the database, the news about it from the server
    private static final int LOAD_DIALOGS = 500;
    private static final int TICK_MS = 500;
    private static final int READY_TICKS = 120;
    private static final int TOPICS_TICKS = 20;
    // the counters come after the answer of the server, one chat after another
    private static final int SETTLED_TICKS = 5;
    // the connection goes to sleep in the background
    private static final int RESUME_TICKS = 20;

    private static final int OPEN_TRIES = 60;
    private static final int OPEN_DELAY_MS = 200;

    private static Run running;

    private DailyDigest() {
    }

    // --- settings ---

    public static boolean isOn(int account) {
        return NekoConfig.aiDigest && isOwner(account);
    }

    private static String getUser(int account) {
        return String.valueOf(UserConfig.getInstance(account).getClientUserId());
    }

    private static boolean isOwner(int account) {
        return UserConfig.getInstance(account).isClientActivated() && NekoConfig.aiDigestUser.equals(getUser(account));
    }

    /** The account that gets the digest, -1 if there is none. */
    public static int getAccount() {
        if (!NekoConfig.aiDigest) {
            return -1;
        }
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (isOwner(account)) {
                return account;
            }
        }
        return -1;
    }

    public static void turnOn(int account) {
        if (!isOwner(account)) {
            setFolders(account, Collections.emptyList());
        }
        NekoConfig.setAiDigest(true);
        reschedule();
    }

    public static void turnOff() {
        NekoConfig.setAiDigest(false);
        if (running != null) {
            running.finish();
        }
        schedule();
        UnreadSummaryHelper.cleanSavedDigest(false);
    }

    /** The first one after a change comes at the next hour and not at once. */
    public static void reschedule() {
        NekoConfig.setAiDigestLast(System.currentTimeMillis());
        schedule();
    }

    /** The ids of the chosen folders, empty for all the chats. */
    public static LinkedHashSet<Integer> getFolders(int account) {
        var folders = new LinkedHashSet<Integer>();
        if (isOwner(account)) {
            for (var folder : NekoConfig.aiDigestFolders.split(",")) {
                if (!folder.isEmpty()) {
                    folders.add(Integer.parseInt(folder));
                }
            }
        }
        return folders;
    }

    public static void setFolders(int account, Collection<Integer> folders) {
        if (NekoConfig.aiDigest && !isOwner(account)) {
            // each account has its own folders
            turnOff();
        }
        NekoConfig.setAiDigestFolders(getUser(account), TextUtils.join(",", folders));
    }

    /** All the chosen folders have been deleted: other chats must not get into the digest instead. */
    private static boolean areFoldersGone(int account) {
        var folders = getFolders(account);
        if (folders.isEmpty()) {
            return false;
        }
        for (var filter : MessagesController.getInstance(account).dialogFilters) {
            if (folders.contains(filter.id)) {
                return false;
            }
        }
        return true;
    }

    /** The user of the digest leaves: nothing about the chats stays on the phone. */
    public static void onLogout(int account) {
        long user = UserConfig.getInstance(account).getClientUserId();
        boolean owner = isOwner(account);
        AndroidUtilities.runOnUIThread(() -> {
            UnreadSummaryHelper.forgetUser(user);
            MessageExplainer.forgetUser(user);
            if (owner) {
                NekoConfig.setAiDigestFolders("", "");
                turnOff();
                NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(ID);
            }
        });
    }

    /** The models that get the chats; a digest can have all the types of them. */
    public static ArrayList<AiClient.Target> getTargets() {
        var targets = new ArrayList<AiClient.Target>();
        var seen = new HashSet<String>();
        for (int chats : new int[]{NekoConfig.AI_CHATS_PRIVATE, NekoConfig.AI_CHATS_GROUPS, NekoConfig.AI_CHATS_CHANNELS}) {
            var target = AiClient.getTarget(chats);
            if (seen.add(target.key)) {
                targets.add(target);
            }
        }
        return targets;
    }

    /** AICore answers only the app on the screen. The downloaded model does it instead, also on the phone. Null if there is none. */
    public static AiClient.Target getBackgroundTarget(AiClient.Target target) {
        return target.provider == NekoConfig.AI_PROVIDER_AICORE ? AiClient.getUnfilteredDeviceTarget() : target;
    }

    // --- the time ---

    /** Also after every start of the app: a stopped app loses its alarms. */
    public static synchronized void schedule() {
        long now = System.currentTimeMillis();
        if (NekoConfig.aiDigestLast > now) {
            // the clock was set back
            NekoConfig.setAiDigestLast(now);
        }
        var context = ApplicationLoader.applicationContext;
        try {
            var alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            var intent = createAlarm(context, ID);
            var soon = createAlarm(context, ID + 1);
            alarms.cancel(intent);
            alarms.cancel(soon);
            if (NekoConfig.aiDigest) {
                long time = DigestTime.next(now, NekoConfig.aiDigestTime, NekoConfig.aiDigestLast, TimeZone.getDefault());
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
        UnreadSummaryHelper.cleanSavedDigest(getAccount() >= 0);
    }

    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            long now = System.currentTimeMillis();
            // otherwise the phone was started, its clock was changed or the app was updated
            boolean start = ACTION_ALARM.equals(intent.getAction()) && NekoConfig.aiDigest && DigestTime.isDue(now, NekoConfig.aiDigestTime, NekoConfig.aiDigestLast, TimeZone.getDefault());
            if (start) {
                NekoConfig.setAiDigestLast(now);
            }
            schedule();
            if (start) {
                startJob(context);
            }
        }
    }

    private static JobInfo.Builder createJob(Context context) {
        // it can wait for the network longer than the phone is on
        return new JobInfo.Builder(ID, new ComponentName(context, Service.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true);
    }

    private static void startJob(Context context) {
        var scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        try {
            // at once and with the network, also while the phone sleeps; the system limits the time of such jobs
            if (Build.VERSION.SDK_INT >= 31 && scheduler.schedule(createJob(context).setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS) {
                return;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        scheduler.schedule(createJob(context).build());
    }

    public static class Service extends JobService {
        private Run run;

        @Override
        public boolean onStartJob(JobParameters params) {
            ApplicationLoader.postInitApplication();
            int account = getAccount();
            // a hidden account must not show itself, as with the messages
            if (account < 0 || PasscodeHelper.isAccountHidden(account)) {
                return false;
            }
            run = new Run(account, () -> jobFinished(params, false));
            running = run;
            run.start();
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            if (run != null && run == running) {
                // no time or no network any more
                run.stop();
                notifyFailed(run.account, null);
            }
            return false;
        }
    }

    // --- the work ---

    /** Waits for the chats, summarizes them and shows the notification. UI thread. */
    private static class Run {
        final int account;
        private final MessagesController controller;
        private final Runnable onDone;
        private final Runnable tick = this::tick;
        private int ticks;
        private int topicsTicks;
        private boolean asked;
        private int settledTicks;
        private int unread;
        private Runnable cancel;

        Run(int account, Runnable onDone) {
            this.account = account;
            this.controller = MessagesController.getInstance(account);
            this.onDone = onDone;
        }

        void start() {
            // after a failure the notification is about a new one
            UnreadSummaryHelper.forgetDigest(account);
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
            running = null;
        }

        private void finish() {
            if (running == this) {
                stop();
                onDone.run();
            }
        }

        private void tick() {
            if (running != this) {
                return;
            }
            if (ticks++ % RESUME_TICKS == 0) {
                ConnectionsManager.getInstance(account).resumeNetworkMaybe();
            }
            if (cancel == null) {
                // after a minute what is known by then has to do
                if (isLoaded(account) && (isSynced() && (hasTopics() || topicsTicks++ >= TOPICS_TICKS) || asked && ticks > READY_TICKS)) {
                    summarize();
                } else if (ticks > READY_TICKS) {
                    notifyFailed(account, LocaleController.getString(R.string.AiDigestNoConnection));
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
            int now = 0;
            for (var dialog : getDialogs(account)) {
                now += dialog.unread_count;
            }
            boolean changing = controller.gettingDifference || controller.isGettingChannelDifference() || now != unread;
            unread = now;
            settledTicks = changing ? 0 : settledTicks + 1;
            return settledTicks >= SETTLED_TICKS;
        }

        /** The unread messages of a forum are counted by its topics. */
        private boolean hasTopics() {
            boolean all = true;
            for (var dialog : getDialogs(account)) {
                if (dialog.unread_count <= 0 || !ChatObject.isForum(controller.getChat(-dialog.id))) {
                    continue;
                }
                var topics = controller.getTopicsController().getTopics(-dialog.id);
                if (topics == null || topics.isEmpty()) {
                    all = false;
                    if (topicsTicks == 0) {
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
            if (areFoldersGone(account)) {
                DailyDigest.notify(account, LocaleController.getString(R.string.AiDigestFoldersGone), false, false);
                finish();
                return;
            }
            var started = UnreadSummaryHelper.summarizeInBackground(account, getDialogs(account), LocaleController.getString(R.string.AiDigest), (text, error, hidden) -> {
                if (error != null) {
                    notifyFailed(account, error);
                } else if (text != null) {
                    notifyDone(account, text, hidden);
                }
                finish();
            });
            if (cancel != null) {
                cancel = started;
            }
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

    /** The chats of the chosen folders. */
    private static ArrayList<TLRPC.Dialog> getDialogs(int account) {
        var controller = MessagesController.getInstance(account);
        var folders = getFolders(account);
        if (folders.isEmpty()) {
            // without the archive, as in the list of all the chats
            return new ArrayList<>(controller.getDialogs(0));
        }
        var dialogs = new LinkedHashSet<TLRPC.Dialog>();
        for (var filter : controller.dialogFilters) {
            if (filter.isDefault() || !folders.contains(filter.id)) {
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

    private static void notifyDone(int account, String text, boolean hidden) {
        notify(account, text.length() > MAX_NOTIFICATION_CHARS ? text.substring(0, MAX_NOTIFICATION_CHARS) + "…" : text, true, hidden);
    }

    /** The notifications about new messages of this chat do not show their text. */
    static boolean hidesPreview(int account, long dialogId) {
        var preferences = MessagesController.getNotificationsSettings(account);
        String key = dialogId > 0 ? "EnablePreviewAll" : ChatObject.isChannelAndNotMegaGroup(MessagesController.getInstance(account).getChat(-dialogId)) ? "EnablePreviewChannel" : "EnablePreviewGroup";
        return !preferences.getBoolean("content_preview_" + dialogId, true) || !preferences.getBoolean(key, true);
    }

    /** @param reason null if the system has stopped it */
    private static void notifyFailed(int account, String reason) {
        String text = LocaleController.getString(R.string.AiDigestTap);
        notify(account, TextUtils.isEmpty(reason) ? text : reason + "\n" + text, false, false);
    }

    private static void notify(int account, String text, boolean isPrivate, boolean isHidden) {
        var context = ApplicationLoader.applicationContext;
        try {
            String title = LocaleController.getString(R.string.AiDigest);
            if (Build.VERSION.SDK_INT >= 26) {
                var channel = new NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_DEFAULT);
                ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(channel);
            }
            var intent = new Intent(context, LaunchActivity.class)
                    .setAction(ACTION_OPEN)
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("currentAccount", account);
            String ready = LocaleController.getString(R.string.AiDigestReady);
            // as with the messages themselves
            boolean hidden = isHidden || isPrivate && (AndroidUtilities.needShowPasscode() || SharedConfig.isWaitingForPasscodeEnter);
            var builder = new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(title)
                    .setContentText(hidden ? ready : text)
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setContentIntent(PendingIntent.getActivity(context, ID, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            if (!hidden) {
                builder.setStyle(new NotificationCompat.BigTextStyle().bigText(text));
            }
            if (isPrivate) {
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(createPublic(context, title, ready));
            }
            NotificationManagerCompat.from(context).notify(ID, builder.build());
        } catch (Exception e) {
            // the notifications are not allowed
            FileLog.e(e);
        }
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
    public static void open(BaseFragment fragment) {
        int account = fragment.getCurrentAccount();
        whenLoaded(account, () -> show(fragment), OPEN_TRIES);
    }

    /** After a tap on the notification; the screen of the app can be still opening. */
    public static void openFromNotification(int account) {
        loadDialogs(account);
        openFromNotification(account, OPEN_TRIES);
    }

    private static void openFromNotification(int account, int tries) {
        AndroidUtilities.runOnUIThread(() -> {
            if (UserConfig.selectedAccount != account || tries <= 0) {
                return;
            }
            var fragment = LaunchActivity.isResumed ? LaunchActivity.getLastFragmentIncludeMainTabs() : null;
            if (fragment == null || fragment.getParentActivity() == null || fragment.isPaused() || !isLoaded(account) || !show(fragment)) {
                openFromNotification(account, tries - 1);
            }
        }, OPEN_DELAY_MS);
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
    private static boolean show(BaseFragment fragment) {
        int account = fragment.getCurrentAccount();
        if (areFoldersGone(account)) {
            BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.AiDigestFoldersGone)).show();
            return true;
        }
        if (running != null && running.account == account) {
            // the user does not wait for the notification
            running.finish();
        }
        UnreadSummaryHelper.loadSavedDigest(account);
        return UnreadSummaryHelper.openDialogs(fragment, LIST, new UnreadSummaryHelper.Starter() {
            @Override
            public void start(int afterId, boolean again) {
                UnreadSummaryHelper.summarizeDialogs(fragment, LIST, getDialogs(account), LocaleController.getString(R.string.AiDigest), this, again);
            }
        });
    }
}

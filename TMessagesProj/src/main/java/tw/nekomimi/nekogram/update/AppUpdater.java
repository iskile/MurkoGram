package tw.nekomimi.nekogram.update;

import android.app.Dialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.content.IntentCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.UpdateAppAlertDialog;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.summary.AiModelDownloader;

/**
 * Updates of the fork: looks at the latest release of its repository, downloads the encrypted APK and hands it over to
 * the system, which checks that it is signed with the same key. UI thread, except where noted.
 */
public final class AppUpdater {

    private static final String CHANNEL = "app_updates";
    private static final int NOTIFICATION_ID = 73101;
    // the app asks by itself when it is opened
    private static final long CHECK_MS = 3 * 60 * 60 * 1000L;
    private static final long RETRY_MS = 10 * 60 * 1000L;
    // the user has been sent to the settings of the system to allow the installation, which can close the app
    private static final long PERMISSION_MS = 5 * 60 * 1000L;

    private static final byte[] KEY = SealedFile.parseKey(BuildConfig.UPDATE_KEY);

    private static final String PREF_UPDATE = "update";
    private static final String PREF_SHOWN = "shown";
    private static final String PREF_PERMISSION = "permission";
    private static final String PREF_INSTALLED = "installed";

    public interface CheckListener {
        /** The error is null if the answer was received. */
        void onChecked(String error);
    }

    private static final class Download implements AiModelDownloader.Listener {
        final UpdateInfo info;
        volatile boolean canceled;
        volatile long done;
        private long shown;

        Download(UpdateInfo info) {
            this.info = info;
        }

        @Override
        public boolean isCanceled() {
            return canceled;
        }

        @Override
        public void onProgress(long done, boolean verifying) {
            if (verifying) {
                return;
            }
            this.done = done;
            long now = SystemClock.elapsedRealtime();
            if (now - shown >= 300) {
                shown = now;
                AndroidUtilities.runOnUIThread(AppUpdater::notifyChanged);
            }
        }
    }

    private static OkHttpClient client;
    private static DispatchQueue downloadQueue;
    private static boolean loaded;
    private static UpdateInfo update;
    private static Download download;
    private static boolean installing;
    // the results of the older ones do not matter
    private static volatile int sessionId;
    private static Dialog permissionDialog;
    // the system has not installed it while another window was on the screen
    private static String lostError;
    private static boolean checking;
    private static long lastAttempt;

    private AppUpdater() {
    }

    /** Only a build made on GitHub and signed with the permanent key can be updated this way. */
    public static boolean isSupported() {
        return KEY != null && BuildConfig.FORK_BUILD > 0 && !TextUtils.isEmpty(BuildConfig.UPDATE_REPO);
    }

    /** Any thread. Not at the start of the app: it is slow to make. */
    private static synchronized OkHttpClient getClient() {
        if (client == null) {
            client = new OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    // the site redirects to its storage, but never to an unencrypted address
                    .followSslRedirects(false)
                    .build();
        }
        return client;
    }

    private static SharedPreferences getPreferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("nekoupdate", Context.MODE_PRIVATE);
    }

    private static File getDirectory() {
        return new File(ApplicationLoader.applicationContext.getNoBackupFilesDir(), "update");
    }

    private static File getFile(UpdateInfo info) {
        return new File(getDirectory(), info.build + ".apk.sealed");
    }

    private static File getPart(UpdateInfo info) {
        return new File(getDirectory(), info.build + ".part");
    }

    private static boolean isNew(UpdateInfo info) {
        return info != null && info.isFor(BuildConfig.FORK_BUILD, BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS);
    }

    private static UpdateInfo getUpdate() {
        if (!loaded) {
            loaded = true;
            if (isSupported()) {
                var info = UpdateInfo.parse(getPreferences().getString(PREF_UPDATE, null));
                setUpdate(isNew(info) ? info : null, null);
            }
        }
        return update;
    }

    /** Forgets the files of other builds. The text is what to remember, null if nothing has changed. */
    private static void setUpdate(UpdateInfo info, String json) {
        update = info;
        if (info == null) {
            getPreferences().edit().remove(PREF_UPDATE).apply();
        } else if (json != null) {
            getPreferences().edit().putString(PREF_UPDATE, json).apply();
        }
        var files = getDirectory().listFiles();
        if (files != null) {
            for (var file : files) {
                if (info == null || !file.equals(getFile(info)) && !file.equals(getPart(info))) {
                    file.delete();
                }
            }
        }
    }

    public static boolean hasUpdate() {
        return getUpdate() != null;
    }

    /** For example "13.4.6 · build 17". */
    public static String getTitle() {
        return LocaleController.formatString(R.string.ForkBuild, getUpdate().version, getUpdate().build);
    }

    public static long getSize() {
        return getUpdate().size;
    }

    public static boolean isDownloading() {
        return download != null;
    }

    public static float getProgress() {
        return download == null ? 0 : download.done / (float) download.info.size;
    }

    public static boolean isReady() {
        return hasUpdate() && download == null && getFile(update).length() == update.size;
    }

    public static boolean isInstalling() {
        return installing;
    }

    private static void notifyChanged() {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
    }

    /** Asks for the latest release, by itself not more often than every few hours. */
    public static void check(boolean force, CheckListener listener) {
        long now = System.currentTimeMillis();
        if (!force && (!NekoConfig.autoCheckUpdates || Math.abs(now - SharedConfig.lastUpdateCheckTime) < CHECK_MS || Math.abs(now - lastAttempt) < RETRY_MS)) {
            return;
        }
        if (checking && !force) {
            return;
        }
        checking = true;
        lastAttempt = now;
        // not the global queue: files wait there to be sent
        Utilities.externalNetworkQueue.postRunnable(() -> {
            String json = null;
            UpdateInfo info = null;
            String error = null;
            var request = new Request.Builder().url(UpdateInfo.getLatestUrl(BuildConfig.UPDATE_REPO)).header("Cache-Control", "no-cache").build();
            try (var response = getClient().newCall(request).execute()) {
                if (response.code() == 200) {
                    // a few kilobytes, no more than a megabyte is read
                    json = response.peekBody(1 << 20).string();
                    info = UpdateInfo.parse(json);
                    if (info == null) {
                        error = "Unexpected " + UpdateInfo.FILE;
                    }
                } else if (response.code() != 404) {
                    // without releases there is nothing newer
                    error = "HTTP " + response.code();
                }
            } catch (Exception e) {
                FileLog.e(e);
                error = getText(e);
            }
            var newJson = json;
            var newInfo = info;
            var newError = error;
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                if (newError == null) {
                    SharedConfig.lastUpdateCheckTime = System.currentTimeMillis();
                    SharedConfig.saveConfig();
                    onReceived(isNew(newInfo) ? newInfo : null, newJson);
                }
                listener.onChecked(newError);
            });
        });
    }

    private static void onReceived(UpdateInfo info, String json) {
        var old = getUpdate();
        if (installing || download != null) {
            // what the user has asked for goes on, the next check brings the newer one
            return;
        }
        if (old == null && info == null || old != null && info != null && json.equals(getPreferences().getString(PREF_UPDATE, null))) {
            return;
        }
        setUpdate(info, json);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
    }

    /** Forgets what was found when the user turns the checks off. */
    public static void onAutoCheckChanged() {
        if (!NekoConfig.autoCheckUpdates && hasUpdate() && download == null && !installing) {
            setUpdate(null, null);
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        }
    }

    /** Tells about the update: once for each build, unless the user has asked. */
    public static void show(boolean force) {
        var activity = LaunchActivity.instance;
        if (!hasUpdate() || installing || download != null || activity == null || activity.isFinishing() || !LaunchActivity.isResumed) {
            return;
        }
        if (!force && (getPreferences().getInt(PREF_SHOWN, 0) >= update.build || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode() || VoIPService.getSharedInstance() != null)) {
            return;
        }
        getPreferences().edit().putInt(PREF_SHOWN, update.build).apply();
        var text = new TLRPC.TL_help_appUpdate();
        text.version = getTitle();
        text.text = update.getChanges(BuildConfig.FORK_BUILD);
        text.document = new TLRPC.TL_document();
        text.document.size = update.size;
        try {
            new UpdateAppAlertDialog(activity, text, 0, () -> {
                if (download == null) {
                    onClick();
                }
            }).show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** The next step: download, cancel the download or install. */
    public static void onClick() {
        if (!hasUpdate() || installing) {
            return;
        }
        if (download != null) {
            download.canceled = true;
            download = null;
            notifyChanged();
        } else if (isReady()) {
            install();
        } else {
            download();
        }
    }

    private static void download() {
        var current = new Download(update);
        var part = getPart(current.info);
        current.done = part.length();
        download = current;
        notifyChanged();
        // one after another: a canceled one can still be writing to the same file
        if (downloadQueue == null) {
            downloadQueue = new DispatchQueue("appUpdateQueue");
        }
        downloadQueue.postRunnable(() -> {
            String error = null;
            try {
                var directory = getDirectory();
                if (!directory.isDirectory() && !directory.mkdirs()) {
                    throw new IOException("Cannot create the directory");
                }
                new AiModelDownloader(getClient(), 2000L).download(current.info.getUrl(BuildConfig.UPDATE_REPO), current.info.size, current.info.sha256, part, getFile(current.info), current);
            } catch (Exception e) {
                if (!current.canceled) {
                    FileLog.e(e);
                }
                error = getText(e);
            }
            var newError = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (download != current) {
                    return;
                }
                download = null;
                notifyChanged();
                if (newError == null) {
                    onDownloaded();
                } else {
                    showError(newError);
                }
            });
        });
    }

    private static void onDownloaded() {
        // later the user finds the button on the main screen
        if (LaunchActivity.instance == null || !LaunchActivity.isResumed) {
            return;
        }
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        var right = AndroidUtilities.isTablet() ? LaunchActivity.instance.getRightActionBarLayout() : null;
        if (VoIPService.getSharedInstance() == null && !(fragment instanceof ChatActivity) && !(right != null && right.getLastFragment() instanceof ChatActivity)) {
            install();
        } else if (fragment != null) {
            // the app closes for the installation: not in the middle of a message
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_download, LocaleController.getString(R.string.UpdateDownloaded), LocaleController.getString(R.string.UpdateInstall), AppUpdater::install).show();
        }
    }

    private static boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || ApplicationLoader.applicationContext.getPackageManager().canRequestPackageInstalls();
    }

    private static void askForPermission(LaunchActivity activity) {
        rememberQuestion();
        var dialog = AlertsCreator.createApkRestrictedDialog(activity, null);
        dialog.setOnDismissListener(d -> {
            if (permissionDialog == dialog) {
                permissionDialog = null;
            }
            // the download can end when nobody looks: the time counts from the answer
            if (!canInstall()) {
                rememberQuestion();
            }
        });
        permissionDialog = dialog;
        dialog.show();
    }

    /** Android 11 closes the app when it gets the permission, the later ones do not. */
    private static void rememberQuestion() {
        getPreferences().edit().putLong(PREF_PERMISSION, System.currentTimeMillis()).apply();
    }

    private static void install() {
        var activity = LaunchActivity.instance;
        if (!isReady() || installing || activity == null) {
            return;
        }
        if (!canInstall()) {
            askForPermission(activity);
            return;
        }
        if (permissionDialog != null) {
            permissionDialog.dismiss();
        }
        installing = true;
        notifyChanged();
        var info = update;
        new Thread(() -> {
            try {
                commit(info);
            } catch (Exception e) {
                FileLog.e(e);
                if (e instanceof SealedFile.DamagedException) {
                    // to download it again
                    getFile(info).delete();
                }
                AndroidUtilities.runOnUIThread(() -> {
                    installing = false;
                    notifyChanged();
                    showError(getText(e));
                });
            }
        }, "appUpdateInstall").start();
    }

    /** Background thread. The APK is decrypted right into the storage of the system, nobody else can read it on the way. */
    private static void commit(UpdateInfo info) throws Exception {
        var context = ApplicationLoader.applicationContext;
        var installer = context.getPackageManager().getPackageInstaller();
        sessionId = 0;
        for (var old : installer.getMySessions()) {
            try {
                installer.abandonSession(old.getSessionId());
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        var file = getFile(info);
        long size = SealedFile.getContentSize(file);
        var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(size);
        if (Build.VERSION.SDK_INT >= 26) {
            params.setInstallReason(PackageManager.INSTALL_REASON_USER);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            // the user has pressed the button in the app already; the system can still ask
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = installer.createSession(params);
        sessionId = id;
        try (var session = installer.openSession(id)) {
            try (var output = session.openWrite("base.apk", 0, size)) {
                SealedFile.open(file, output, KEY, info.build);
                session.fsync(output);
            }
            getPreferences().edit().putInt(PREF_INSTALLED, info.build).commit();
            var intent = new Intent(context, Receiver.class).setAction(Receiver.ACTION_STATUS);
            // the system adds the result to it
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getBroadcast(context, id, intent, flags).getIntentSender());
        } catch (Exception e) {
            installer.abandonSession(id);
            throw e;
        }
    }

    /** Called when the app comes to the screen. */
    public static void onResume() {
        if (!isSupported()) {
            return;
        }
        getNotificationManager().cancel(NOTIFICATION_ID);
        if (lostError != null) {
            var error = lostError;
            lostError = null;
            showError(error);
        }
        long asked = getPreferences().getLong(PREF_PERMISSION, 0);
        if (asked == 0) {
            return;
        }
        boolean late = Math.abs(System.currentTimeMillis() - asked) >= PERMISSION_MS;
        // the user can come back once without the permission and then give it
        if (late || canInstall()) {
            getPreferences().edit().remove(PREF_PERMISSION).apply();
            if (!late) {
                install();
            }
        }
    }

    private static String getText(Exception e) {
        return TextUtils.isEmpty(e.getLocalizedMessage()) ? e.getClass().getSimpleName() : e.getLocalizedMessage();
    }

    private static void showError(String error) {
        var activity = LaunchActivity.instance;
        if (activity == null || !LaunchActivity.isResumed) {
            return;
        }
        try {
            AlertsCreator.createSimpleAlert(activity, LocaleController.getString(R.string.UpdateNekogram), LocaleController.formatString(R.string.UpdateFailed, error)).show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static NotificationManager getNotificationManager() {
        return (NotificationManager) ApplicationLoader.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    /** The app is closed by the installation and may not open itself again. */
    private static void notifyInstalled(Context context) {
        if (getPreferences().getInt(PREF_INSTALLED, 0) != BuildConfig.FORK_BUILD) {
            return;
        }
        getPreferences().edit().remove(PREF_INSTALLED).apply();
        if (Build.VERSION.SDK_INT >= 26) {
            getNotificationManager().createNotificationChannel(new NotificationChannel(CHANNEL, LocaleController.getString(R.string.UpdateChannel), NotificationManager.IMPORTANCE_HIGH));
        }
        var open = new Intent(context, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getNotificationManager().notify(NOTIFICATION_ID, new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setColor(NekoConfig.getNotificationColor())
                .setContentTitle(LocaleController.formatString(R.string.UpdateInstalled, BuildConfig.FORK_BUILD))
                .setContentText(LocaleController.getString(R.string.UpdateInstalledNotification))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, open, PendingIntent.FLAG_IMMUTABLE))
                .build());
        if (Settings.canDrawOverlays(context)) {
            // only such apps may come to the screen by themselves; the notification goes away then
            try {
                context.startActivity(open);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    public static class Receiver extends BroadcastReceiver {

        static final String ACTION_STATUS = "status";

        @Override
        public void onReceive(Context context, Intent intent) {
            if (!isSupported()) {
                return;
            }
            if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
                // the file is not needed any more
                getUpdate();
                notifyInstalled(context);
            } else if (ACTION_STATUS.equals(intent.getAction())) {
                onStatus(intent);
            }
        }

        private static void onStatus(Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_SUCCESS || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0) != sessionId) {
                return;
            }
            // the window of the system can be closed without an answer, so the button works again right away
            installing = false;
            notifyChanged();
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                var confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent.class);
                var activity = LaunchActivity.instance;
                if (confirm != null && activity != null) {
                    try {
                        activity.startActivity(confirm);
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
                return;
            }
            var message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            // the system has one status for the antivirus and for the user who has changed their mind
            boolean blocked = message != null && message.startsWith("INSTALL_FAILED_VERIFICATION");
            if (status == PackageInstaller.STATUS_FAILURE_ABORTED && !blocked) {
                return;
            }
            var error = blocked ? LocaleController.getString(R.string.UpdateBlocked) : TextUtils.isEmpty(message) ? String.valueOf(status) : message;
            if (LaunchActivity.isResumed) {
                showError(error);
            } else {
                // the window of the antivirus is above the app
                lostError = error;
            }
        }
    }
}

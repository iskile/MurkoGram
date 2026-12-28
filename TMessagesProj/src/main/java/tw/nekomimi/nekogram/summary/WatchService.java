package tw.nekomimi.nekogram.summary;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;

/**
 * Keeps the app and its connection alive for the subscriptions that must tell at once, see {@link Watcher}. The system
 * asks for a notification that stays.
 */
public class WatchService extends Service {

    private static final int NOTIFICATION_ID = 73099;
    private static final String CHANNEL = "ai_watch_service";
    // the server tells about new messages itself, but not about channels that the user has not joined
    private static final long CHECK_MS = 3 * 60 * 1000L;
    // the phone is woken up for it, the system makes the pauses longer if it sleeps for long
    private static final long SLEEP_CHECK_MS = 5 * 60 * 1000L;
    private static final long MAX_CHECK_MS = 2 * 60 * 1000L;
    private static final String ACTION_CHECK = "check";

    // false until the service has really started: one that is stopped before that crashes the app
    private static boolean running;

    private final Runnable check = this::check;
    private Watcher.Run run;
    private PowerManager.WakeLock wakeLock;

    static boolean isRunning() {
        return running;
    }

    static void update(boolean needed) {
        if (!needed && !running) {
            return;
        }
        var context = ApplicationLoader.applicationContext;
        try {
            // it stops itself if nobody needs it
            var intent = new Intent(context, WatchService.class);
            if (running) {
                context.startService(intent);
            } else {
                ContextCompat.startForegroundService(context, intent);
            }
        } catch (Exception e) {
            // the system does not allow it while the app is in the background; the job still checks from time to time
            FileLog.e(e);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ApplicationLoader.postInitApplication();
        var names = new ArrayList<String>();
        for (var watch : Watcher.getInstant()) {
            names.add(Watcher.getTitle(watch));
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(TextUtils.join(", ", names)), Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);
        } catch (Exception e) {
            FileLog.e(e);
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        if (names.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_CHECK.equals(intent.getAction())) {
            check();
        } else if (run == null) {
            schedule();
        }
        return START_STICKY;
    }

    private PendingIntent createAlarm() {
        // the service is there already, so it needs no permission to start in the background
        return PendingIntent.getService(this, 0, new Intent(this, WatchService.class).setAction(ACTION_CHECK), PendingIntent.FLAG_IMMUTABLE);
    }

    private void schedule() {
        AndroidUtilities.cancelRunOnUIThread(check);
        AndroidUtilities.runOnUIThread(check, CHECK_MS);
        try {
            // the clock of the first one stands still while the phone sleeps
            ((AlarmManager) getSystemService(Context.ALARM_SERVICE)).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + SLEEP_CHECK_MS, createAlarm());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private Notification createNotification(String names) {
        if (Build.VERSION.SDK_INT >= 26) {
            var channel = new NotificationChannel(CHANNEL, LocaleController.getString(R.string.AiWatchService), NotificationManager.IMPORTANCE_MIN);
            channel.setShowBadge(false);
            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(channel);
        }
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(LocaleController.getString(R.string.AiWatchService))
                .setContentText(names)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .setShowWhen(false)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setContentIntent(PendingIntent.getActivity(this, NOTIFICATION_ID, new Intent(this, LaunchActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    private void check() {
        AndroidUtilities.cancelRunOnUIThread(check);
        if (run != null) {
            return;
        }
        if (wakeLock == null) {
            wakeLock = ((PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nekogram:watch");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire(MAX_CHECK_MS);
        run = new Watcher.Run(true, () -> {
            run = null;
            schedule();
            wakeLock.release();
        });
        run.start();
    }

    @Override
    public void onDestroy() {
        running = false;
        AndroidUtilities.cancelRunOnUIThread(check);
        if (run != null) {
            run.stop();
            run = null;
        }
        if (wakeLock != null) {
            wakeLock.release();
        }
        ((AlarmManager) getSystemService(Context.ALARM_SERVICE)).cancel(createAlarm());
        super.onDestroy();
    }
}

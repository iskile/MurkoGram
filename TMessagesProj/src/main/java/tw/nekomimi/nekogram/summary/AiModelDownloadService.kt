package tw.nekomimi.nekogram.summary

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationsController
import org.telegram.messenger.R
import tw.nekomimi.nekogram.NekoConfig

/** Shows the progress of [AiModelStore.download] and keeps the app running until it ends. */
class AiModelDownloadService : Service() {

    private val listener = Runnable { update() }
    private var builder: NotificationCompat.Builder? = null
    private var shownPercent = -1
    private var shownVerifying = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AiModelStore.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        update()
        return START_NOT_STICKY
    }

    private fun update() {
        val download = AiModelStore.download
        if (download == null) {
            stop()
            return
        }
        val percent = download.percent
        val verifying = download.verifying
        if (percent == shownPercent && verifying == shownVerifying) {
            return
        }
        shownPercent = percent
        shownVerifying = verifying
        val builder = builder ?: run {
            NotificationsController.checkOtherNotificationsChannel()
            NotificationCompat.Builder(this, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(download.model.title)
                .setColor(NekoConfig.getNotificationColor())
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setOnlyAlertOnce(true)
                .also { builder = it }
        }
        builder.setContentText(
            if (verifying) LocaleController.getString(R.string.AiDeviceVerifying)
            else LocaleController.formatString(R.string.AiDeviceDownloading, percent)
        )
        builder.setProgress(100, percent, false)
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException: the download goes on while the app is open
            FileLog.e(e)
        }
    }

    private fun stop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // dataSync time limit is exhausted (6 hours a day in background since Android 15), the service must stop now
        AiModelStore.pause()
        stop()
    }

    override fun onDestroy() {
        AiModelStore.removeListener(listener)
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 6731
    }
}

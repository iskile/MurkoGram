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

/** Keeps the app running while the user signs in to ChatGPT in the browser, see [ChatGptClient.signIn]. */
class ChatGptLoginService : Service() {

    private val listener = Runnable { update() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ChatGptClient.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationsController.checkOtherNotificationsChannel()
        // a tap does nothing: opening the app would close the tab of the browser with the unfinished sign-in
        val notification = NotificationCompat.Builder(this, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(LocaleController.getString(R.string.ChatGptSignIn))
            .setContentText(LocaleController.getString(R.string.ChatGptInBrowser))
            .setColor(NekoConfig.getNotificationColor())
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            FileLog.e(e)
        }
        update()
        return START_NOT_STICKY
    }

    private fun update() {
        val status = ChatGptClient.status
        if (status != ChatGptClient.Status.BROWSER && status != ChatGptClient.Status.CHECKING) {
            stop()
        }
    }

    private fun stop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stop()
    }

    override fun onDestroy() {
        ChatGptClient.removeListener(listener)
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 6732
    }
}

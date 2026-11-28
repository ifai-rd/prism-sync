package app.prismsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the receiver (HTTP server + DNS-SD advertisement) alive while the app is in the
 * background, so an iPhone can back up to this phone without the app being on screen.
 */
class ReceiverService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "接收文件", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, ID, build("等待接收", "同一 Wi-Fi 下的设备可以发送文件到这台手机", null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val state = (application as PrismApp).state
        state.start()
        lifecycleScope.launch {
            while (true) {
                val inc = state.incoming.value
                val n = if (inc.active) build("正在接收 · 来自 ${inc.from}",
                    "已收到 ${inc.files} 个文件" + (inc.lastName?.let { " · $it" } ?: ""), true)
                else build("等待接收", "同一 Wi-Fi 下的设备可以发送文件到这台手机", null)
                nm.notify(ID, n)
                delay(1500)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            (application as PrismApp).state.stop()
            stopSelf()
        }
        return START_STICKY
    }

    private fun build(title: String, text: String, progress: Boolean?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ReceiverService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_arrows)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "停止接收", stop)
            .apply { if (progress == true) setProgress(0, 0, true) }
            .build()
    }

    companion object {
        private const val CHANNEL = "receive"
        private const val ID = 7
        private const val ACTION_STOP = "app.prismsync.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ReceiverService::class.java))
        }
    }
}

package com.lightningstudio.watchrss.phone.connection.watchs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.lightningstudio.watchrss.phone.HomeActivity
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class WatchSBookService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as PhoneCompanionApplication).container.watchSBooks
    private var observed: WatchSBookTransfer? = null

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val transfer = controller.transfer.value
        if (transfer == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (transfer === observed) return START_NOT_STICKY
        observed = transfer
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Watch S 蓝牙传书", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification(transfer, transfer.status.value.percent))
        controller.serviceForeground(true)
        scope.launch {
            transfer.status.first { status ->
                if (!status.finished) manager.notify(ID, notification(transfer, status.percent))
                status.finished
            }
            transfer.close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun notification(transfer: WatchSBookTransfer, percent: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("正在发送《${transfer.title}》 $percent%")
            .setProgress(100, percent, false).setContentIntent(open).setOngoing(true).build()
    }

    override fun onDestroy() {
        scope.cancel()
        controller.serviceForeground(false)
        observed?.let { if (!it.status.value.finished) it.fail("蓝牙发送服务已停止") }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "watchs-books"
        private const val ID = 7064
        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, WatchSBookService::class.java))
    }
}

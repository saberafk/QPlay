package com.andrerinas.openheadunit.location

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.qplay.hicar.AppIntents

class GpsLocationService : Service() {
    private var gpsLocation: GpsLocation? = null
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        // 服务被创建/重建的那一刻必须留痕：进程被杀后定位是在什么时候重新起来的，
        // 是判断「断连时定位是否也一起没了」的时间基准。
        AppLog.i("GpsLocationService: onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.i("GpsLocationService: onStartCommand startId=$startId flags=$flags"
                + " 复用实例=${gpsLocation != null}")
        // Android 8.0+ 后台启动服务会被限制、且非前台服务很容易在切后台后被回收。
        // 定位采样随 ICCOA/AA 链路运行，必须立即进前台把生命周期钉住。
        if (!enterForeground()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (gpsLocation == null) {
            gpsLocation = GpsLocation(this)
        }

        gpsLocation?.start()

        // 不用 START_STICKY：本服务的生命周期由调用方显式 start/stop（AapService 连接时、
        // IccoaManager 随链路起停）。粘性重启会让它在链路已经结束时自己又跑起来，
        // 而那边的 locationFeedRunning 还以为是"停着的"，两边从此对不上。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 进程被杀 / 链路结束时都会走到这里，但 onDestroy 不保证被调用（强杀就是直接没）。
        // 所以「有没有这一行」本身就是判据：断连现场附近若没有它，说明定位采样还在跑。
        AppLog.i("GpsLocationService: onDestroy")
        gpsLocation?.stop()
        gpsLocation = null
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        super.onDestroy()
    }

    private fun enterForeground(): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            inForeground = true
            true
        } catch (e: RuntimeException) {
            AppLog.w("GpsLocationService: 无法进入前台，停止定位服务: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(App.defaultChannel) != null) return
        val channel = NotificationChannel(
            App.defaultChannel,
            "QPlay 定位服务",
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = "定位采样运行期间显示"
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification() = NotificationCompat.Builder(this, App.defaultChannel)
        .setSmallIcon(R.drawable.ic_stat_aa)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(getString(R.string.gps_location_running))
        .setContentIntent(AppIntents.openApp(this))
        .build()

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        AppLog.i("GpsLocationService: onTaskRemoved（任务被划掉，服务可能被回收）")
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    companion object {
        private const val NOTIFICATION_ID = 73

        fun intent(context: Context): Intent {
            return Intent(context, GpsLocationService::class.java)
        }
    }

}

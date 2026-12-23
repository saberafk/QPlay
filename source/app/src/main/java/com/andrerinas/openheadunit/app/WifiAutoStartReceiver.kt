package com.andrerinas.openheadunit.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.AutoStartUiPolicy
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ProjectionVisibility
import com.andrerinas.openheadunit.utils.Settings
import android.os.SystemClock
import android.os.Build
import android.os.UserManager

class WifiAutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WifiManager.NETWORK_STATE_CHANGED_ACTION) return

        val networkInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO)
        }

        if (networkInfo != null && networkInfo.isConnected) {
            checkAndStart(context)
        }
    }

    companion object {
        fun checkAndStart(context: Context) {
            // 锁定启动阶段先不碰 App.provide / credential storage；解锁后 USER_UNLOCKED 会
            // 拉起 AapService 并再次执行 checkAndStart。
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                userManager?.isUserUnlocked == false
            ) {
                AppLog.d("WifiAutoStartReceiver: Device locked, deferring WiFi auto-start check.")
                return
            }
            // Read settings from device-protected storage for maximum reliability
            if (!Settings.isAutoStartOnWifiEnabled(context)) return
            val targetSsid = Settings.getAutoStartWifiSsid(context).removeSurrounding("\"")
            if (targetSsid.isEmpty()) return

            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wifiInfo: WifiInfo? = wifiManager.connectionInfo
            
            val currentSsid = resolveCurrentSsid(wifiManager, wifiInfo)
            if (currentSsid == null || currentSsid == "<unknown ssid>") {
                // Android 8.1 在系统定位关闭时会把 SSID 脱敏为 <unknown ssid>，即使已授予
                // 定位权限。configuredNetworks 按 networkId 匹配是兜底；两条路都拿不到时
                // 只能记录明确诊断，避免静默失效。
                AppLog.w("WifiAutoStartReceiver: 无法读取当前 SSID（Android 8.1 需定位权限且系统定位开启）")
                return
            }

            AppLog.d("WifiAutoStartReceiver: Checking WiFi: $currentSsid (Target: $targetSsid)")

            if (currentSsid.equals(targetSsid, ignoreCase = true)) {
                AppLog.i("WifiAutoStartReceiver: MATCH! Starting AapService via WiFi Auto-start...")

                // Don't trigger if already connected
                if (App.provide(context).commManager.isConnected) {
                    AppLog.d("WifiAutoStartReceiver: Already connected to Android Auto. Ignoring event.")
                    return
                }

                // Start the service
                val serviceIntent = Intent(context, AapService::class.java)
                try {
                    ContextCompat.startForegroundService(context, serviceIntent)
                } catch (e: Exception) {
                    AppLog.e("Failed to start AapService from background: ${e.message}")
                }

                // Same gate as the Bluetooth auto-start, sharing its cooldown: this path raises
                // MainActivity too, and on API 29+ it does so through a full-screen-intent
                // notification, which is exactly the escape hatch background-activity-start blocking
                // leaves open. Waking the service above is untouched — only the visible half is
                // gated. Note this also runs from AapService's startup check, which the Bluetooth
                // path itself triggers, so without a shared window the two would fire back to back.
                val decision = AutoStartUiPolicy.evaluate(
                    projectionOnScreen = ProjectionVisibility.isOnScreen(context),
                    now = SystemClock.elapsedRealtime(),
                )
                if (!decision.launch) {
                    AppLog.i("WifiAutoStartReceiver: 本次 WiFi 自启动不拉起界面（${decision.suppressed}）")
                    return
                }

                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_LAUNCH_SOURCE, "WiFi auto-start")
                }

                // Android < 10 (API < 29): Direct startActivity works without background restrictions
                // and prevents opening/locking the system notification shade on Android 6/7 head units.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    try {
                        context.startActivity(launchIntent)
                        AppLog.i("WifiAutoStartReceiver: Direct startActivity succeeded (API ${Build.VERSION.SDK_INT} < 29).")
                        return
                    } catch (e: Exception) {
                        AppLog.w("WifiAutoStartReceiver: Direct startActivity failed, falling back to notification: ${e.message}")
                    }
                }

                // Android 10+ (API 29+): FullScreenIntent notification fallback for OS background restrictions
                val pendingIntent = PendingIntent.getActivity(
                    context, 0, launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
                )

                val notification = NotificationCompat.Builder(context, App.bootStartChannel)
                    .setSmallIcon(R.drawable.ic_stat_aa)
                    .setContentTitle(context.getString(R.string.wifi_autostart_title))
                    .setContentText(context.getString(R.string.wifi_autostart_content, currentSsid))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_EVENT)
                    .setAutoCancel(true)
                    .setFullScreenIntent(pendingIntent, true)
                    .setContentIntent(pendingIntent)
                    .build()

                val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.notify(99, notification)
                AppLog.i("WifiAutoStartReceiver: Triggered FullScreenIntent notification.")
            }
        }

        @Suppress("DEPRECATION")
        private fun resolveCurrentSsid(wifiManager: WifiManager, wifiInfo: WifiInfo?): String? {
            val direct = wifiInfo?.ssid?.removeSurrounding("\"")
            if (!direct.isNullOrBlank() && direct != "<unknown ssid>") return direct
            val networkId = wifiInfo?.networkId ?: -1
            if (networkId < 0) return null
            return runCatching {
                wifiManager.configuredNetworks
                    ?.firstOrNull { it.networkId == networkId }
                    ?.SSID
                    ?.removeSurrounding("\"")
                    ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
            }.onFailure {
                AppLog.d("WifiAutoStartReceiver: configuredNetworks fallback failed: ${it.message}")
            }.getOrNull()
        }
    }
}

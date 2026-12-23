package com.andrerinas.openheadunit.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.AutoStartUiPolicy
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ProjectionVisibility
import com.andrerinas.openheadunit.utils.Settings
import android.os.SystemClock
import android.os.UserManager
import android.os.Build

/** MATCH 日志节流：同一手机反复 ACL 重连时，5 分钟内只记第一次（行驶中 BT ACL 每 10–40 秒连断一次）。 */
private const val MATCH_LOG_THROTTLE_MS = 300_000L
private var lastMatchLogAtMs = 0L

class AutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        // Use device-protected storage so the BT MACs are readable during locked boot
        val targetMacs = Settings.getAutoStartBtMacs(context)

        if (targetMacs.isEmpty()) return
        
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        val isLocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                      userManager?.isUserUnlocked == false
        
        // [FIX] Don't trigger auto-start if we are already connected!
        // This prevents activity restarts if BT reconnects during a session.
        if (!isLocked && com.andrerinas.openheadunit.App.provide(context).commManager.isConnected) {
            AppLog.d("AutoStartReceiver: Already connected to Android Auto. Ignoring BT event.")
            return
        }

        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }

            // 降噪：BT ACL 在行驶中会以 10–40 秒为周期连断（实测一晚 19 连/20 断），
            // 下面两行 + AapService 的两行原本每次 ACL_CONNECTED 都打，4 行 × 19 次
            // 就把自有点额度吃掉一半。设备名/配对态这些细节 BtLinkMonitor 已经记得更全，
            // 这里降到 d 级（诊断报表只收 INFO 以上），MATCH 行加 5 分钟节流。
            AppLog.d("BT Device connected: ${device?.name} (${device?.address})")

            if (device != null && targetMacs.contains(device.address)) {
                if (SystemClock.elapsedRealtime() - lastMatchLogAtMs > MATCH_LOG_THROTTLE_MS) {
                    lastMatchLogAtMs = SystemClock.elapsedRealtime()
                    AppLog.i("MATCH! Starting AapService via Bluetooth Auto-start...")
                }

                // LOCKED_BOOT / Direct Boot 阶段凭证存储不可用，AapService 也不是
                // directBootAware；此时不能起服务或拉界面，否则必然失败或闪退。
                // 先把事件落到设备保护存储，等 USER_UNLOCKED 后由 BootCompleteReceiver 补拉。
                if (isLocked) {
                    Settings.setPendingBtAutoStart(context, true)
                    AppLog.i("AutoStartReceiver: 锁定启动阶段暂存蓝牙自启，待解锁后补拉（device=${device.name ?: device.address}）")
                    return
                }

                launchForMatchedDevice(context, device.name ?: device.address)
            }
        }
    }

    companion object {
        /**
         * 解锁后补拉锁定期间暂存的蓝牙自启；返回是否消费了挂起事件。
         * 与正常 ACL_CONNECTED 匹配走同一套服务/界面拉起逻辑，避免两条路径状态不一致。
         */
        fun resumePending(context: Context): Boolean {
            if (!Settings.consumePendingBtAutoStart(context)) return false
            if (com.andrerinas.openheadunit.App.provide(context).commManager.isConnected) {
                AppLog.d("AutoStartReceiver: 解锁后补拉跳过，已连接。")
                return true
            }
            AppLog.i("AutoStartReceiver: 解锁后补拉暂存的蓝牙自启")
            launchForMatchedDevice(context, null)
            return true
        }

        private fun launchForMatchedDevice(context: Context, deviceLabel: String?) {
            // Start the service to make the app alive. Explicit action so onStartCommand
            // re-arms wireless mode even if the service process was already running from
            // an earlier session (onCreate's init only runs once) — see ACTION_BT_AUTO_START.
            val serviceIntent = Intent(context, AapService::class.java).setAction(AapService.ACTION_BT_AUTO_START)
            var serviceStarted = true
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: Exception) {
                serviceStarted = false
                AppLog.e("Failed to start AapService from background: ${e.message}")
            }

            // Only this connect may show something — see AutoStartUiPolicy. The phone's Bluetooth
            // link flaps in bursts, and every ACL_CONNECTED used to drag MainActivity in front of
            // the mirror. Starting the service above is untouched; this gates the visible half
            // only, exactly where the regression was. The stamp is shared with the Wi-Fi
            // auto-start, which AapService re-runs from right here.
            val decision = AutoStartUiPolicy.evaluate(
                projectionOnScreen = ProjectionVisibility.isOnScreen(context),
                now = SystemClock.elapsedRealtime(),
            )
            if (!decision.launch) {
                // INFO, not debug: the in-app report collects INFO, and this line is the whole
                // proof that a spontaneous jump was correctly refused.
                AppLog.i("AutoStartReceiver: 本次蓝牙自启动不拉起界面（${decision.suppressed}）")
                return
            }

            // Also attempt to start the UI (might be blocked on Android 10+ without special permission)
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(MainActivity.EXTRA_LAUNCH_SOURCE, "Bluetooth auto-start")
            }
            try {
                context.startActivity(launchIntent)
            } catch (e: Exception) {
                AppLog.w("Could not start UI from background (expected on Android 10+): ${e.message}")
            }

            // Android 12+ refuses a background foreground-service start unless the app is
            // exempt, and a blocked startActivity() does not throw, so nothing above would
            // bring the app up. A full-screen notification is still allowed to open the
            // activity, which starts the service itself — as WifiAutoStartReceiver does.
            if (!serviceStarted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                showLaunchNotification(context, launchIntent, deviceLabel)
            }
        }

        private fun showLaunchNotification(context: Context, launchIntent: Intent, deviceLabel: String?) {
            try {
                val pendingIntent = PendingIntent.getActivity(
                    context, 0, launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val label = deviceLabel?.takeIf { it.isNotBlank() } ?: "Bluetooth"
                val notification = NotificationCompat.Builder(context, App.bootStartChannel)
                    .setSmallIcon(R.drawable.ic_stat_aa)
                    .setContentTitle(context.getString(R.string.auto_start_bt_label))
                    .setContentText(context.getString(R.string.wifi_autostart_content, label))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_EVENT)
                    .setAutoCancel(true)
                    .setFullScreenIntent(pendingIntent, true)
                    .setContentIntent(pendingIntent)
                    .build()
                val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.notify(BT_AUTO_START_NOTIFICATION_ID, notification)
                AppLog.i("AutoStartReceiver: Triggered FullScreenIntent notification.")
            } catch (e: Exception) {
                AppLog.e("AutoStartReceiver: Could not post launch notification: ${e.message}")
            }
        }

        // WifiAutoStartReceiver uses 99; kept apart so one does not replace the other.
        private const val BT_AUTO_START_NOTIFICATION_ID = 98
    }
}
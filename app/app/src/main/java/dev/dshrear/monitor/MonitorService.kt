package dev.dshrear.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the engine connection alive AND keeps the rear-panel
 * dashboard posted on the back screen (display 1).
 *
 * Placement strategy (verified on Xiaomi 17 Pro Max / HyperOS 3): the app declares
 * `miui.rear.policy=1` in the manifest (app + RearScreenActivity), which makes HyperOS
 * allow its activities on the rear display. A rooted `am start --display 1` then starts
 * RearScreenActivity DIRECTLY on display 1 — no launch on the main screen, no task move,
 * no pull-back loop. (Without the policy declaration the framework logs "should not allow
 * app" and refuses every rear start, which forced the old launch-on-front-then-move path
 * that flashed the dashboard on the main screen.) This mirrors how the TingYu / Magic
 * Rear / chicken-rear apps place content on the Xiaomi rear panel.
 *
 * A watchdog re-posts the dashboard when it disappears (panel reset / process reclaimed),
 * respecting a cooldown after a manual exit so the official card page stays reachable.
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var coverJob: Job? = null

    @Volatile private var lastRearLaunchAt = 0L

    companion object {
        const val CHANNEL_ID = "dsh-rear-monitor"
        const val NOTIF_ID = 1
        const val ACTION_START = "dev.dshrear.monitor.START"
        const val ACTION_STOP = "dev.dshrear.monitor.STOP"
        const val ACTION_CALIBRATE = "dev.dshrear.monitor.CALIBRATE"
        const val ACTION_OPEN_REAR = "dev.dshrear.monitor.OPEN_REAR"

        fun start(context: Context) {
            send(context, ACTION_START)
        }

        fun stop(context: Context) {
            send(context, ACTION_STOP)
        }

        /** Post the rear dashboard and jump straight into lens calibration. */
        fun calibrate(context: Context) {
            send(context, ACTION_CALIBRATE)
        }

        /** Explicit "open rear screen": clears a clean-exit flag and force-posts the card
         *  to the front of display 1 (re-asserts if covered, relaunches if gone). */
        fun openRear(context: Context) {
            send(context, ACTION_OPEN_REAR)
        }

        private fun send(context: Context, action: String) {
            val intent = Intent(context, MonitorService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notif: Notification = buildNotification("监控运行中")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                coverJob?.cancel()
                coverJob = null
                RearMonitor.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            }
            ACTION_CALIBRATE -> {
                ensureMonitoring()
                launchRear(calibrate = true)
                observeCover()
                START_STICKY
            }
            ACTION_OPEN_REAR -> {
                // Explicit "open rear screen" from the main panel: clear any clean-exit flag
                // and force the card to the front of display 1.
                RearScreenActivity.userExitedRear = false
                ensureMonitoring()
                launchRear(calibrate = false)
                observeCover()
                START_STICKY
            }
            else -> {
                ensureMonitoring()
                // Post the dashboard on the rear panel (no-op when it is already up).
                if (!RearScreenActivity.postedOnRear) launchRear(calibrate = false)
                observeCover()
                START_STICKY
            }
        }
    }

    /** Start the engine link if credentials are configured; refresh the notification. */
    private fun ensureMonitoring() {
        val prefs = Prefs(this)
        if (prefs.baseUrl.isNotEmpty() && prefs.cookieHeader() != null) {
            runCatching { RearMonitor.start(this, prefs) }
                .onFailure { android.util.Log.e("dsh-rear", "monitor start failed", it) }
            startForeground(NOTIF_ID, buildNotification("监控运行中 · ${prefs.baseUrl}"))
        } else {
            startForeground(NOTIF_ID, buildNotification("未配置引擎连接"))
        }
    }

    /**
     * Start RearScreenActivity directly on the rear display (display 1) via a rooted
     * `am start --display 1`. The manifest's `miui.rear.policy=1` is what lets HyperOS
     * allow this. Debounced so the watchdog and a manual tap never double-launch (a
     * duplicate of this singleTask activity would yank its task around).
     */
    private fun launchRear(calibrate: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastRearLaunchAt < 1500) return
        lastRearLaunchAt = now
        val extra = if (calibrate) " -e calibrate true" else ""
        val cmd = "am start --display 1 -n dev.dshrear.monitor/.RearScreenActivity$extra -f 0x10000000"
        scope.launch(Dispatchers.IO) {
            val r = Root.exec(cmd, 10)
            rearLog("背屏: launchRear(calibrate=$calibrate) rc=${r?.code} out=${r?.output?.trim()?.take(110)}")
        }
    }

    /**
     * Continuous cover: keep the dashboard posted on the rear panel. Re-launches it via
     * the rooted `am start --display 1` when it is gone (panel reset / process reclaimed),
     * but stays quiet while a launch/move is in flight and during the cooldown after a
     * manual exit (so the official card page stays reachable for a while).
     */
    private fun observeCover() {
        if (coverJob?.isActive == true) return
        coverJob = scope.launch {
            var lastReassertAt = 0L
            var tick = 0
            rearLog("背屏: watchdog 启动 (coverJob)")
            while (isActive) {
                delay(2500)
                try {
                    tick++
                    val launching = RearScreenActivity.launching
                    val exited = RearScreenActivity.userExitedRear
                    val cooldownOk = System.currentTimeMillis() >= RearScreenActivity.exitCooldownUntil
                    val posted = RearScreenActivity.postedOnRear
                    val visible = RearScreenActivity.isVisible
                    // Heartbeat every ~10s: shows exactly what the watchdog observes so we
                    // can tell why it does or does not re-assert after a double-tap wake.
                    if (tick % 4 == 1) {
                        rearLog("背屏: watchdog#$tick posted=$posted visible=$visible exited=$exited launching=$launching cooldownOk=$cooldownOk")
                    }
                    if (exited || launching || !cooldownOk) continue
                    // Only act when the card is genuinely NOT visible. Gating on `visible`
                    // (not just `posted`) is what kills the re-post death-loop: postedOnRear
                    // can go stale (false) while the activity is in fact up and resumed on the
                    // rear display — re-launching then just fires onNewIntent, never resets the
                    // flag, and the watchdog re-fires every 2.5s forever, churning the activity
                    // (freezing the status-ring animation + stealing focus from the keyboard).
                    if (!visible) {
                        if (!posted) {
                            // Card is gone (panel reset / process reclaimed / clean exit without
                            // the flag) — re-post it so the rear panel stays covered.
                            rearLog("背屏: watchdog 重投（卡片不在背屏）")
                            launchRear(calibrate = false)
                        } else {
                            // Card is alive but covered by the rear home (e.g. after a
                            // double-tap wake) or the panel dozed. Re-assert every ~2s.
                            val now = System.currentTimeMillis()
                            if (now - lastReassertAt > 2000) {
                                lastReassertAt = now
                                rearLog("背屏: watchdog 重assert（卡片被盖住/休眠）")
                                launchRear(calibrate = false)
                            }
                        }
                    }
                } catch (e: Exception) {
                    rearLog("背屏: watchdog 异常: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun rearLog(msg: String) {
        if (!Prefs(this).verboseLogs) return
        android.util.Log.i("dsh-rear", msg)
        runCatching {
            val f = java.io.File(getExternalFilesDir(null), "discover.log")
            f.appendText("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg\n")
        }
    }

    override fun onDestroy() {
        coverJob?.cancel()
        coverJob = null
        RearMonitor.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "DSH 背屏监控", NotificationManager.IMPORTANCE_MIN),
                )
            }
            // Drop the stale channel id an earlier build used, so the user's notification
            // settings show a single entry. (MIUI caches channel importance, so recreating
            // an existing channel won't lower it — deleting the unused id is the clean reset.)
            nm.deleteNotificationChannel("dsh-rear-monitor-min")
        }
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("DSH 背屏助手")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
}

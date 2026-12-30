package com.hubery.byd.auto.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.hubery.byd.auto.R
import com.hubery.byd.auto.adb.LocalAdbClient
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AccessibilityRecoveryPolicy
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.FloatVoiceBallManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class BYDGuardianService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val checkInProgress = AtomicBoolean(false)
    private var currentRetryCount = 0
    private var lastKnownAccessibilityRunning = false

    // force-toggle 失败后的退避时长：避免对处于 Binding 卡死状态的服务持续搅动设置
    private var forceToggleBackoffMs = MIN_BACKOFF_MS
    // 本地 ADB 不可用时的退避：避免在未开启 ADB 的车机上每 3 秒重试连接
    private var adbUnavailableBackoffMs = MIN_ADB_BACKOFF_MS
    // 僵死态强制重启的冷却：force-stop 会杀掉本进程，重启后此字段归零；
    // 若重启后仍未恢复，至少等待该间隔再考虑下一次 force-stop，避免循环自毁。
    private var lastForceRestartAt = 0L
    private var destroyed = false

    private val checkRunnable = Runnable { runGuardianCheck() }

    // 悬浮球看门狗：独立于无障碍恢复退避，始终按较短周期确保悬浮球仍附加在 WindowManager 上
    private val ballWatchRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                FloatVoiceBallManager.ensureShown(applicationContext)
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed to ensure floating voice ball", e)
            }
            mainHandler.postDelayed(this, BALL_CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        FileLogger.i(TAG, "Guardian service created")

        startForegroundService()

        // 启动后先快速确保一次悬浮球，再进入周期看护
        mainHandler.postDelayed(ballWatchRunnable, BALL_FIRST_CHECK_DELAY_MS)
        // 延迟一段时间后开始周期性检查（避免开机刚开始阶段与常规的 recovery 冲突）
        mainHandler.postDelayed(checkRunnable, INITIAL_DELAY_MS)
    }

    private fun runGuardianCheck() {
        if (destroyed) return
        if (!checkInProgress.compareAndSet(false, true)) {
            scheduleNext(CHECK_INTERVAL_MS)
            return
        }
        try {
            executor.execute {
                val nextDelay = try {
                    performPeriodicTaskBlocking()
                } catch (e: Exception) {
                    FileLogger.e(TAG, "Guardian periodic task failed", e)
                    CHECK_INTERVAL_MS
                }
                mainHandler.post {
                    checkInProgress.set(false)
                    if (!destroyed) {
                        scheduleNext(nextDelay)
                    }
                }
            }
        } catch (e: Exception) {
            checkInProgress.set(false)
            FileLogger.e(TAG, "Failed to submit guardian task", e)
        }
    }

    private fun scheduleNext(delayMs: Long) {
        mainHandler.removeCallbacks(checkRunnable)
        if (!destroyed) {
            mainHandler.postDelayed(checkRunnable, delayMs)
        }
    }

    /**
     * 在 IO 线程执行 ADB 连接/命令，避免主线程 NetworkOnMainThreadException。
     * @return 下一次检查的延迟毫秒数
     */
    private fun performPeriodicTaskBlocking(): Long {
        val bydOrWaydroid =
            com.hubery.byd.auto.sdk.BYDReflectUtil.hasBydSdk() ||
                com.hubery.byd.auto.sdk.BYDReflectUtil.isWaydroidEnv()
        if (!bydOrWaydroid) {
            // 非比亚迪/非 Waydroid 环境不执行本地 ADB 自愈，避免普通手机上触发 USB 调试授权弹窗
            return NON_BYD_CHECK_INTERVAL_MS
        }
        if (NavBarAccessibilityService.isRunning) {
            if (!lastKnownAccessibilityRunning) {
                FileLogger.i(TAG, "Guardian: accessibility service is running")
                lastKnownAccessibilityRunning = true
                // 无障碍恢复后顺带确保悬浮球处于显示状态
                FloatVoiceBallManager.ensureShown(applicationContext)
            }
            if (currentRetryCount > 0) {
                FileLogger.i(TAG, "Accessibility is running normally. Resetting retry count.")
                currentRetryCount = 0
            }
            adbUnavailableBackoffMs = MIN_ADB_BACKOFF_MS
            forceToggleBackoffMs = MIN_BACKOFF_MS
            return CHECK_INTERVAL_MS
        }
        lastKnownAccessibilityRunning = false

        // 开机初期给系统自行绑定无障碍服务的静默窗口：只观察、不改写 settings，
        // 避免 Guardian 反复 toggle 打断正常绑定、把「慢绑定」搅成「僵死态」。
        val elapsedRealtime = SystemClock.elapsedRealtime()
        if (AccessibilityRecoveryPolicy.shouldDeferAfterBoot(elapsedRealtime)) {
            FileLogger.i(
                TAG,
                "Guardian: accessibility not running yet, within boot bind grace" +
                    " (elapsed=${elapsedRealtime}ms < ${AccessibilityRecoveryPolicy.BOOT_BIND_GRACE_MS}ms);" +
                    " observe only, no settings writes"
            )
            currentRetryCount = 0
            return CHECK_INTERVAL_MS
        }

        val adbCmd = LocalAdbClient.getInstance(applicationContext)
        val isAdbReady = try {
            adbCmd.generateConnection()
        } catch (e: Exception) {
            FileLogger.e(TAG, "Local ADB connection check failed", e)
            false
        }

        if (!isAdbReady) {
            adbUnavailableBackoffMs = minOf(adbUnavailableBackoffMs * 2, MAX_ADB_BACKOFF_MS)
            FileLogger.w(
                TAG,
                "Local ADB unavailable; accessibility recovery paused for ${adbUnavailableBackoffMs}ms"
            )
            return adbUnavailableBackoffMs
        }
        adbUnavailableBackoffMs = MIN_ADB_BACKOFF_MS

        currentRetryCount++
        val forceToggle = currentRetryCount >= 3
        FileLogger.w(
            TAG,
            "Accessibility not running! Retry count: $currentRetryCount forceToggle=$forceToggle"
        )

        val outcome = try {
            AccessibilityRecoveryManager.recoverBlocking(
                context = applicationContext,
                forceToggle = forceToggle,
                adbWaitMs = 0L
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "Accessibility recovery execution failed", e)
            null
        }

        if (outcome == null) {
            return if (forceToggle) {
                currentRetryCount = 0
                nextForceToggleBackoff()
            } else {
                CHECK_INTERVAL_MS
            }
        }

        if (outcome.runningAfter) {
            FileLogger.i(
                TAG,
                "Guardian: accessibility recovered action=${outcome.action}" +
                    " hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}"
            )
            lastKnownAccessibilityRunning = true
            currentRetryCount = 0
            forceToggleBackoffMs = MIN_BACKOFF_MS
            adbUnavailableBackoffMs = MIN_ADB_BACKOFF_MS
            FloatVoiceBallManager.ensureShown(applicationContext)
            return CHECK_INTERVAL_MS
        }

        val appliedForceToggle =
            forceToggle && outcome.action == AccessibilityRecoveryPolicy.Action.FORCE_TOGGLE
        if (appliedForceToggle) {
            // 完整重写仍未恢复。若系统设置里已启用且服务在列表、但绑定僵死，
            // 单靠改 settings 无法重新绑定，升级为 am force-stop + 重新拉起进程。
            currentRetryCount = 0
            val stuckBinding = outcome.hasServiceAfter && outcome.enabledAfter && !outcome.runningAfter
            val now = System.currentTimeMillis()
            if (stuckBinding && now - lastForceRestartAt >= FORCE_RESTART_COOLDOWN_MS) {
                lastForceRestartAt = now
                val dispatched = AccessibilityRecoveryManager.forceRestartAppBlocking(
                    applicationContext,
                    outcome.servicesAfter
                )
                FileLogger.w(
                    TAG,
                    "Accessibility binding stuck; dispatched force-stop+relaunch=$dispatched" +
                        " (hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter})"
                )
                // 若 force-stop 成功，本进程即将终止；给一个较长兜底间隔以防未真正退出。
                return FORCE_RESTART_COOLDOWN_MS
            }
            val delayMs = nextForceToggleBackoff()
            FileLogger.e(
                TAG,
                "Accessibility failed 3 times, force restart did not recover" +
                    " (hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}" +
                    " failedCommands=${outcome.failedCommands}" +
                    " stuckBinding=$stuckBinding sinceLastForceRestart=${now - lastForceRestartAt}ms);" +
                    " next retry in ${delayMs}ms"
            )
            return delayMs
        }

        if (forceToggle) {
            // 本轮实际执行的是追加/启用而非完整重写，重置计数后尽快复查是否已绑定成功
            currentRetryCount = 0
        }
        return CHECK_INTERVAL_MS
    }

    private fun nextForceToggleBackoff(): Long {
        val delayMs = forceToggleBackoffMs
        forceToggleBackoffMs = minOf(
            (forceToggleBackoffMs * 2).coerceAtLeast(MIN_BACKOFF_MS),
            MAX_BACKOFF_MS
        )
        return delayMs
    }

    private fun startForegroundService() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channelId = GUARDIAN_CHANNEL_ID
                val channelName = "Hubery 守护服务"
                val channel = NotificationChannel(
                    channelId,
                    channelName,
                    NotificationManager.IMPORTANCE_MIN
                )
                channel.description = "保持无障碍辅助服务与语音悬浮球持续可用"
                val manager = getSystemService(NotificationManager::class.java)
                manager?.createNotificationChannel(channel)

                val notification = NotificationCompat.Builder(this, channelId)
                    .setContentTitle("Hubery 车机助手")
                    .setContentText("守护服务正在运行 · 无障碍与悬浮球自愈")
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .build()

                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        GUARDIAN_NOTIFICATION_ID,
                        notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(GUARDIAN_NOTIFICATION_ID, notification)
                }
                FileLogger.i(TAG, "Guardian Foreground service started successfully")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to start guardian foreground service", e)
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(checkRunnable)
        mainHandler.removeCallbacks(ballWatchRunnable)
        executor.shutdownNow()
        FileLogger.w(TAG, "Guardian service destroyed")
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RECOVER_NOW && !destroyed) {
            FileLogger.i(TAG, "Guardian immediate recovery requested")
            mainHandler.removeCallbacks(checkRunnable)
            mainHandler.post(checkRunnable)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        FileLogger.w(TAG, "Guardian task removed; scheduling restart")
        ServiceRestartScheduler.scheduleRestart(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    companion object {
        private const val NON_BYD_CHECK_INTERVAL_MS = 60_000L
        private const val TAG = "BYDGuardianService"
        private const val GUARDIAN_CHANNEL_ID = "byd_guardian_channel"
        private const val GUARDIAN_NOTIFICATION_ID = 1112
        const val ACTION_RECOVER_NOW = "com.hubery.byd.auto.action.RECOVER_ACCESSIBILITY_NOW"
        private const val INITIAL_DELAY_MS = 15_000L
        private const val CHECK_INTERVAL_MS = 3_000L
        private const val BALL_FIRST_CHECK_DELAY_MS = 2_000L
        private const val BALL_CHECK_INTERVAL_MS = 5_000L
        private const val MIN_ADB_BACKOFF_MS = 15_000L
        private const val MAX_ADB_BACKOFF_MS = 120_000L
        private const val MIN_BACKOFF_MS = 30_000L
        private const val MAX_BACKOFF_MS = 300_000L
        private const val FORCE_RESTART_COOLDOWN_MS = 120_000L

        fun start(context: Context) {
            try {
                val intent = Intent(context.applicationContext, BYDGuardianService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed to start GuardianService", e)
            }
        }
    }
}

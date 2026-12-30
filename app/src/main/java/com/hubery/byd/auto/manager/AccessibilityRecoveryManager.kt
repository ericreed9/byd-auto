package com.hubery.byd.auto.manager

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.hubery.byd.auto.adb.LocalAdbClient
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import java.util.concurrent.Executors

/**
 * 无障碍服务（NavBarAccessibilityService）自愈执行器。
 *
 * 通过本地 ADB（uid=2000，具备 WRITE_SECURE_SETTINGS）读取并修正系统设置：
 * 1. 服务不在 `enabled_accessibility_services` -> 保留其它服务并追加本服务，再 0→1；
 * 2. 在列表但 `accessibility_enabled=0` -> 置 1；
 * 3. 在列表且已开启但仍未运行 -> 完整重写（先从列表移除本服务，再写回）+ 0→1，
 *    触发系统 AccessibilityManagerService 重新读取并绑定服务；
 * 每次写入后都回读校验，并等待系统回调 onServiceConnected 使 isRunning 变为 true。
 *
 * 所有调用串行化，避免 Guardian 与界面同时写设置互相覆盖。
 */
internal object AccessibilityRecoveryManager {
    private const val TAG = "AccessibilityRecovery"
    private const val SETTING_SERVICES = "enabled_accessibility_services"
    private const val SETTING_ENABLED = "accessibility_enabled"
    private const val ADB_POLL_INTERVAL_MS = 500L
    private const val TOGGLE_GAP_MS = 300L
    private const val CLEAN_GAP_MS = 350L
    private const val BIND_WAIT_MS = 3_000L
    private const val BIND_POLL_MS = 120L

    private val lock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AccessibilityRecovery").apply { isDaemon = true }
    }

    data class Outcome(
        val action: AccessibilityRecoveryPolicy.Action,
        val adbConnected: Boolean,
        val servicesBefore: String,
        val enabledBefore: Boolean,
        val servicesAfter: String,
        val enabledAfter: Boolean,
        val hasServiceAfter: Boolean,
        val runningAfter: Boolean,
        val failedCommands: Int
    ) {
        val success: Boolean get() = runningAfter
    }

    /**
     * 异步修复（回调在主线程）。供 Activity/向导页等 UI 入口调用。
     */
    fun recoverAsync(
        context: Context,
        forceToggle: Boolean = false,
        adbWaitMs: Long = 2_500L,
        callback: ((Outcome) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        asyncExecutor.execute {
            val outcome = try {
                recoverBlocking(appContext, forceToggle, adbWaitMs)
            } catch (e: Exception) {
                FileLogger.e(TAG, "Async accessibility recovery failed", e)
                emptyOutcome(adbConnected = false)
            }
            if (callback != null) {
                Handler(Looper.getMainLooper()).post { callback(outcome) }
            }
        }
    }

    /**
     * 同步修复（阻塞调用线程，必须在 IO 线程调用）。
     * @param adbWaitMs 等待本地 ADB 就绪的最长时间；Guardian 已确认 ADB 就绪可传 0。
     */
    fun recoverBlocking(
        context: Context,
        forceToggle: Boolean = false,
        adbWaitMs: Long = 0L
    ): Outcome = synchronized(lock) {
        val appContext = context.applicationContext
        val adb = LocalAdbClient.getInstance(appContext)

        if (!connectAdb(adb, adbWaitMs)) {
            val services = readSecureSetting(adb, appContext, SETTING_SERVICES)
            val enabledRaw = readSecureSetting(adb, appContext, SETTING_ENABLED)
            FileLogger.w(
                TAG,
                "Guardian: accessibility settings=${services.ifBlank { "<empty>" }}" +
                    " enabled=$enabledRaw running=${NavBarAccessibilityService.isRunning}" +
                    " action=SKIP_ADB_UNAVAILABLE"
            )
            return Outcome(
                action = AccessibilityRecoveryPolicy.Action.NONE,
                adbConnected = false,
                servicesBefore = services,
                enabledBefore = AccessibilityRecoveryPolicy.isEnabledValue(enabledRaw),
                servicesAfter = services,
                enabledAfter = AccessibilityRecoveryPolicy.isEnabledValue(enabledRaw),
                hasServiceAfter = AccessibilityRecoveryPolicy.containsService(services),
                runningAfter = NavBarAccessibilityService.isRunning,
                failedCommands = 0
            )
        }

        val servicesBeforeRaw = readSecureSetting(adb, appContext, SETTING_SERVICES)
        val enabledBeforeRaw = readSecureSetting(adb, appContext, SETTING_ENABLED)
        val state = AccessibilityRecoveryPolicy.State(
            servicesRaw = servicesBeforeRaw,
            accessibilityEnabled = AccessibilityRecoveryPolicy.isEnabledValue(enabledBeforeRaw)
        )
        val runningBefore = NavBarAccessibilityService.isRunning
        val action = AccessibilityRecoveryPolicy.plan(state, runningBefore, forceToggle)

        FileLogger.i(
            TAG,
            "Guardian: accessibility settings=${servicesBeforeRaw.ifBlank { "<empty>" }}" +
                " enabled=${if (state.accessibilityEnabled) 1 else 0}" +
                " running=$runningBefore action=$action forceToggle=$forceToggle"
        )

        var failedCommands = 0
        when (action) {
            AccessibilityRecoveryPolicy.Action.NONE -> Unit

            AccessibilityRecoveryPolicy.Action.APPEND_SERVICE -> {
                val updated = AccessibilityRecoveryPolicy.appendService(servicesBeforeRaw)
                failedCommands += runCommand(
                    adb,
                    AccessibilityRecoveryPolicy.commandPutServices(updated),
                    "append service"
                )
                failedCommands += toggleAccessibility(adb)
            }

            AccessibilityRecoveryPolicy.Action.ENABLE_ACCESSIBILITY -> {
                failedCommands += runCommand(
                    adb,
                    AccessibilityRecoveryPolicy.commandEnableAccessibility(),
                    "enable accessibility"
                )
            }

            AccessibilityRecoveryPolicy.Action.TOGGLE_ACCESSIBILITY -> {
                failedCommands += toggleAccessibility(adb)
            }

            AccessibilityRecoveryPolicy.Action.FORCE_TOGGLE -> {
                val cleaned = AccessibilityRecoveryPolicy.removeService(servicesBeforeRaw)
                FileLogger.i(
                    TAG,
                    "Guardian: force toggle clean our service, remaining=" +
                        cleaned.ifBlank { "<empty>" }
                )
                failedCommands += runCommand(
                    adb,
                    AccessibilityRecoveryPolicy.commandPutServices(cleaned),
                    "force-toggle clean"
                )
                Thread.sleep(CLEAN_GAP_MS)
                // 清理后重新读一次，尽量保留清理期间可能出现的其它服务
                val afterCleanRaw = readSecureSetting(adb, appContext, SETTING_SERVICES)
                val baseForRestore = if (AccessibilityRecoveryPolicy.containsService(afterCleanRaw)) {
                    cleaned
                } else {
                    afterCleanRaw
                }
                val restored = AccessibilityRecoveryPolicy.appendService(baseForRestore)
                failedCommands += runCommand(
                    adb,
                    AccessibilityRecoveryPolicy.commandPutServices(restored),
                    "force-toggle restore"
                )
                failedCommands += toggleAccessibility(adb)
            }
        }

        if (action != AccessibilityRecoveryPolicy.Action.NONE) {
            waitForBind()
        }

        // 回读校验：以系统设置真实值为准，而不是假设命令成功
        val servicesAfterRaw = readSecureSetting(adb, appContext, SETTING_SERVICES)
        val enabledAfterRaw = readSecureSetting(adb, appContext, SETTING_ENABLED)
        val hasServiceAfter = AccessibilityRecoveryPolicy.containsService(servicesAfterRaw)
        val runningAfter = NavBarAccessibilityService.isRunning
        val result = Outcome(
            action = action,
            adbConnected = true,
            servicesBefore = servicesBeforeRaw,
            enabledBefore = state.accessibilityEnabled,
            servicesAfter = servicesAfterRaw,
            enabledAfter = AccessibilityRecoveryPolicy.isEnabledValue(enabledAfterRaw),
            hasServiceAfter = hasServiceAfter,
            runningAfter = runningAfter,
            failedCommands = failedCommands
        )
        FileLogger.i(
            TAG,
            "Guardian: recovery result action=$action failedCommands=$failedCommands" +
                " services=${servicesAfterRaw.ifBlank { "<empty>" }}" +
                " enabled=${if (result.enabledAfter) 1 else 0}" +
                " hasService=$hasServiceAfter running=$runningAfter"
        )
        result
    }

    private fun emptyOutcome(adbConnected: Boolean): Outcome = Outcome(
        action = AccessibilityRecoveryPolicy.Action.NONE,
        adbConnected = adbConnected,
        servicesBefore = "",
        enabledBefore = false,
        servicesAfter = "",
        enabledAfter = false,
        hasServiceAfter = false,
        runningAfter = NavBarAccessibilityService.isRunning,
        failedCommands = 0
    )

    private fun connectAdb(adb: LocalAdbClient, adbWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + adbWaitMs.coerceAtLeast(0L)
        while (true) {
            val connected = try {
                adb.generateConnection()
            } catch (e: Exception) {
                FileLogger.e(TAG, "Local ADB connection check failed", e)
                false
            }
            if (connected) return true
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(ADB_POLL_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /**
     * 优先通过 shell 读取（验证 shell 写入路径），shell 输出为空/错误时回退到 ContentResolver。
     */
    private fun readSecureSetting(adb: LocalAdbClient, context: Context, key: String): String {
        val raw = try {
            adb.exec("settings get secure $key", 3_000)
        } catch (e: Exception) {
            FileLogger.w(TAG, "settings get $key via shell failed: ${e.message}")
            null
        }
        val sanitized = AccessibilityRecoveryPolicy.sanitizeSettingOutput(raw)
        if (sanitized != null) return sanitized
        if (raw != null && raw.trim().equals("null", ignoreCase = true)) return ""
        return try {
            Settings.Secure.getString(context.contentResolver, key).orEmpty()
        } catch (e: Exception) {
            FileLogger.w(TAG, "settings get $key via resolver failed: ${e.message}")
            ""
        }
    }

    private fun runCommand(adb: LocalAdbClient, command: String, label: String): Int {
        val output = try {
            adb.exec(command, 3_000)
        } catch (e: Exception) {
            FileLogger.e(TAG, "Executed [$label] failed", e)
            return 1
        }
        val failed = PermissionAutoGrantShell.isCommandOutputFailure(output)
        FileLogger.i(TAG, "Executed [$label] -> ${output?.trim().orEmpty()}")
        return if (failed) 1 else 0
    }

    private fun toggleAccessibility(adb: LocalAdbClient): Int {
        var failed = runCommand(
            adb,
            AccessibilityRecoveryPolicy.commandDisableAccessibility(),
            "accessibility disable"
        )
        try {
            Thread.sleep(TOGGLE_GAP_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        failed += runCommand(
            adb,
            AccessibilityRecoveryPolicy.commandEnableAccessibility(),
            "accessibility enable"
        )
        return failed
    }

    /**
     * 界面自测专用：以当前系统启用列表为基础触发一次 force-stop + 重新拉起，
     * 与 Guardian 僵死态兜底走完全相同的链路，用于纯点击验证「被杀后能否自动恢复」。
     */
    fun startSelfTestForceRestart(context: Context): Boolean {
        val appContext = context.applicationContext
        val adb = LocalAdbClient.getInstance(appContext)
        val servicesRaw = readSecureSetting(adb, appContext, SETTING_SERVICES)
        return forceRestartAppBlocking(appContext, servicesRaw)
    }

    /**
     * 僵死态兜底：通过本地 ADB 强制停止本应用并重新拉起，清除系统侧僵死的无障碍绑定记录。
     *
     * am force-stop 杀的是本应用进程，而 ADB shell 命令运行在独立 shell 进程中，
     * 因此同一条命令里的后续 settings / am start 会继续执行；当前进程随 force-stop
     * 终止属于预期，捕获连接中断后直接返回。
     */
    fun forceRestartAppBlocking(context: Context, servicesRaw: String): Boolean = synchronized(lock) {
        val appContext = context.applicationContext
        val adb = LocalAdbClient.getInstance(appContext)
        if (!connectAdb(adb, 0L)) {
            FileLogger.w(TAG, "Force restart skipped: local ADB unavailable")
            return@synchronized false
        }
        val command = AccessibilityRecoveryPolicy.commandForceStopAndRelaunch(servicesRaw)
        FileLogger.w(TAG, "Guardian: accessibility binding stuck, force-stopping and relaunching app")
        try {
            val output = adb.exec(command, 5_000)
            FileLogger.i(TAG, "Executed [force-stop and relaunch] -> ${output?.trim().orEmpty()}")
        } catch (e: Exception) {
            // force-stop 终止本进程会导致 ADB 流关闭，属预期结果
            FileLogger.i(TAG, "Force restart dispatched; local process terminated: ${e.message}")
        }
        true
    }

    /**
     * 系统绑定无障碍服务并回调 onServiceConnected 需要一点时间，短暂轮询避免误判失败。
     */
    private fun waitForBind() {
        val deadline = System.currentTimeMillis() + BIND_WAIT_MS
        while (!NavBarAccessibilityService.isRunning && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(BIND_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }
}
